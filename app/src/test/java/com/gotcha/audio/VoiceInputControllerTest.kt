package com.gotcha.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_retry_or_cancel),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
        assertTrue(failure.detail!!.contains("Server error", ignoreCase = true))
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
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_empty_transcript),
            failure!!.message
        )
        assertFalse(failure.message.contains('\n'))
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
    fun `an API server failure recovered after relaunch keeps its HTTP wording`() = runTest {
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
                failure = StoredFailure(
                    type = SttFailureType.SERVER.name,
                    detail = "upstream boom",
                    httpCode = 500,
                    provider = AudioProvider.API.name
                )
            )
        }

        val voice = controller(this)

        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_retry_or_cancel),
            failure!!.message
        )
        assertTrue(failure.detail!!.contains("500"))
        assertFalse(
            "an API failure must not be described as a device error",
            failure.detail!!.contains("Device speech", ignoreCase = true)
        )
        assertTrue("the saved audio is retryable", failure.canRetry)
        assertTrue(store.audioFile(seed).isFile)
    }

    @Test
    fun `a new failure writes its provider into the sidecar`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)

        voice.fail(
            recording,
            SttFailures.fromHttpCode(500, "upstream boom", application.stringLookup())
        )

        val stored = store.load(recording.id)?.failure
        assertNotNull(stored)
        assertEquals(AudioProvider.API.name, stored!!.provider)
        assertEquals(500, stored.httpCode)
        // Reading it back never falls back to the device wording.
        val recovered = SttFailures.fromStored(stored, application.stringLookup())
        assertFalse(recovered.message.contains("Device speech", ignoreCase = true))
    }

    @Test
    fun `call recordings recovered after process death are handed to the chat`() = runTest {
        // After a force-stop there is no call window any more: a PTT and a
        // hands-free recording must still be reachable from the chat card.
        val ptt = store.create(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(ptt).writeBytes(ByteArray(2048) { 9 })
        store.update(ptt.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(
                    type = SttFailureType.SERVER.name,
                    httpCode = 500,
                    provider = AudioProvider.API.name
                )
            )
        }
        val handsFree = store.create(
            origin = VoiceOrigin.CALL_HANDS_FREE,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/wav"
        )!!
        store.audioFile(handsFree).writeBytes(ByteArray(1024) { 3 })
        store.update(handsFree.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(
                    type = SttFailureType.NETWORK.name,
                    provider = AudioProvider.API.name
                )
            )
        }

        val voice = controller(this)

        assertEquals(VoiceOrigin.CHAT, store.load(ptt.id)?.origin)
        assertEquals(VoiceOrigin.CHAT, store.load(handsFree.id)?.origin)
        val chat = voice.state(VoiceOrigin.CHAT)
        assertEquals(VoiceInputPhase.FAILED, chat.phase)
        assertNotNull(chat.failure)
        assertTrue(
            "the chat card must point at one of the recovered recordings",
            chat.failure!!.recordingId == ptt.id || chat.failure!!.recordingId == handsFree.id
        )
        assertTrue(chat.failure!!.canRetry)
        assertTrue(store.audioFile(ptt).isFile)
        assertTrue(store.audioFile(handsFree).isFile)
        assertNull(voice.state(VoiceOrigin.CALL_PTT).failure)
        assertNull(voice.state(VoiceOrigin.CALL_HANDS_FREE).failure)
    }

    @Test
    fun `restore never moves a call that is recording right now`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        capture.file.writeBytes(ByteArray(1024) { 1 })

        voice.restore()

        assertEquals(VoiceOrigin.CALL_PTT, store.load(capture.recording.id)?.origin)
        // recover() settles an interrupted capture to READY; the origin, which
        // is what this guard protects, must not move.
        assertEquals(VoiceRecordingState.READY, store.load(capture.recording.id)?.state)
        assertTrue(capture.file.isFile)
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
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_try_again_or_cancel),
            failure.message
        )
        assertFalse("card message must stay single-line without recognizer paragraph", failure.message.contains('\n'))
        assertTrue(failure.detail!!.contains("Network", ignoreCase = true))
        assertEquals("half a sentence", failure.partialTranscript)
        assertFalse(voice.retry(recording.id))
    }

    @Test
    fun `a zero-byte recording reports empty recording and requires re-record`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        val recording = voice.markCaptured(capture, 0)

        var delivered: Result<String>? = null
        voice.transcribe(recording, transcriber = { Result.success("never") }, onResult = { delivered = it })
        advanceUntilIdle()

        assertTrue(delivered!!.isFailure)
        assertEquals(SttFailureType.EMPTY_AUDIO.name, store.load(recording.id)?.failure?.type)
        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertFalse(failure!!.canRetry)
        assertTrue(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_empty_recording),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
    }

    @Test
    fun `a server failure on a zero-byte file shows empty recording and keeps diagnostics`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        val recording = voice.markCaptured(capture, 0)

        voice.fail(recording, SttFailures.fromHttpCode(500, "upstream boom", application.stringLookup()))

        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertFalse(failure!!.canRetry)
        assertTrue(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_empty_recording),
            failure.message
        )
        assertTrue(failure.detail!!.contains("500"))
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
        assertEquals(SttFailureType.MISSING_AUDIO.name, store.load(recording.id)?.failure?.type)
        val failure = voice.state(VoiceOrigin.CHAT).failure
        assertNotNull(failure)
        assertFalse(failure!!.canRetry)
        assertTrue(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_missing_audio),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
    }

    @Test
    fun `detach keeps an in-flight capture's audio and hands it to the target`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(4096) { 7 })

        val moved = voice.detach(capture.recording.id, VoiceOrigin.CHAT)

        assertNotNull("ending a call must not drop the audio", moved)
        assertEquals(VoiceOrigin.CHAT, store.load(capture.recording.id)?.origin)
        assertEquals(VoiceRecordingState.FAILED, store.load(capture.recording.id)?.state)
        assertEquals(SttFailureType.INTERRUPTED.name, store.load(capture.recording.id)?.failure?.type)
        assertTrue(capture.file.isFile)
        val chat = voice.state(VoiceOrigin.CHAT)
        assertEquals(VoiceInputPhase.FAILED, chat.phase)
        assertTrue(chat.failure!!.canRetry)
        assertNull(voice.state(VoiceOrigin.CALL_PTT).failure)
    }

    @Test
    fun `detach transfers a failed recognizer session with its partial text`() = runTest {
        val voice = controller(this)
        val recording = voice.beginRecognizer(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.ANDROID,
            model = "android",
            language = "en-US"
        )!!
        voice.fail(
            recording,
            SttFailures.fromSpeechCode(
                android.speech.SpeechRecognizer.ERROR_NETWORK,
                application.stringLookup()
            ),
            partial = "half a sentence"
        )

        val moved = voice.detach(recording.id, VoiceOrigin.CHAT, partial = "half a sentence")

        assertNotNull("a no-audio failure still belongs to the user", moved)
        val chat = voice.state(VoiceOrigin.CHAT)
        assertEquals(VoiceInputPhase.FAILED, chat.phase)
        assertEquals(recording.id, chat.failure!!.recordingId)
        assertEquals("half a sentence", chat.failure!!.partialTranscript)
        assertFalse("the recognizer has no audio, so Retry re-records", chat.failure!!.canRetry)
        assertTrue(chat.failure!!.requiresReRecord)
        assertTrue(store.load(recording.id) != null)
    }

    @Test
    fun `detach drops only a capture with no audio, no partial and no failure`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!

        val moved = voice.detach(capture.recording.id, VoiceOrigin.CHAT)

        assertNull(moved)
        assertTrue(store.list().isEmpty())
        assertNull(voice.state(VoiceOrigin.CALL_PTT).failure)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
    }

    @Test
    fun `a recognizer session carries the previous partial into the next attempt`() = runTest {
        val voice = controller(this)
        val recording = voice.beginRecognizer(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.ANDROID,
            model = "android",
            language = "en-US",
            partialTranscript = "what it already heard"
        )!!

        assertEquals("what it already heard", store.load(recording.id)?.partialTranscript)
        assertEquals("what it already heard", recording.partialTranscript)
    }

    @Test
    fun `cancel during transcription cannot deliver or resurrect the result`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        val gate = CompletableDeferred<Result<String>>()
        var delivered: Result<String>? = null

        voice.transcribe(
            recording = recording,
            transcriber = { gate.await() },
            onResult = { delivered = it }
        )
        runCurrent()
        // The user taps Cancel while the upload is in flight.
        voice.cancel(recording.id)
        gate.complete(Result.success("late transcript"))
        advanceUntilIdle()

        assertNull("Cancel must not be followed by a transcript", delivered)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CHAT).phase)
        assertFalse(capture.file.exists())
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

    @Test
    fun `markTranscribing and markCaptured hold TRANSCRIBING without dropping the recording`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)

        voice.markTranscribing(capture.recording)
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
        assertEquals(VoiceRecordingState.RECORDING, store.load(capture.recording.id)?.state)

        val ready = voice.markCaptured(capture, 1500, nextPhase = VoiceInputPhase.TRANSCRIBING)
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
        assertEquals(VoiceRecordingState.READY, store.load(ready.id)?.state)
        assertEquals(ready.id, voice.state(VoiceOrigin.CHAT).recordingId)
    }

    @Test
    fun `transcribe and retry hold TRANSCRIBING while in flight and clear on failure success and cancel`() = runTest {
        val voice = controller(this)
        val capture = newCapture(voice)
        val recording = voice.markCaptured(capture, 1000, nextPhase = VoiceInputPhase.TRANSCRIBING)
        val firstGate = CompletableDeferred<Result<String>>()

        voice.transcribe(recording, transcriber = { firstGate.await() })
        runCurrent()
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)

        firstGate.complete(Result.failure(IOException("HTTP 500: server down")))
        advanceUntilIdle()
        assertEquals(VoiceInputPhase.FAILED, voice.state(VoiceOrigin.CHAT).phase)
        assertNotNull(voice.state(VoiceOrigin.CHAT).failure)

        val retryGate = CompletableDeferred<Result<String>>()
        assertTrue(voice.retry(recording.id, transcriber = { retryGate.await() }))
        runCurrent()
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)

        voice.cancel(recording.id)
        retryGate.complete(Result.success("late"))
        advanceUntilIdle()
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CHAT).phase)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)

        val secondCapture = newCapture(voice)
        val secondRecording = voice.markCaptured(secondCapture, 1000)
        val successGate = CompletableDeferred<Result<String>>()
        voice.transcribe(secondRecording, transcriber = { successGate.await() }, onResult = {})
        runCurrent()
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)

        successGate.complete(Result.success("done"))
        advanceUntilIdle()
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CHAT).phase)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
    }

    @Test
    fun `restore does not steal a call recording that is transcribing`() = runTest {
        val voice = controller(this)
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        capture.file.writeBytes(ByteArray(1024) { 2 })
        voice.markTranscribing(capture.recording)

        voice.restore()

        assertEquals(VoiceOrigin.CALL_PTT, store.load(capture.recording.id)?.origin)
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CALL_PTT).phase)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
    }

    @Test
    fun `restore does not overwrite an active phase with an older failed same-origin sidecar`() = runTest {
        val voice = controller(this)
        val older = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(older).writeBytes(ByteArray(1024) { 5 })
        store.update(older.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.SERVER.name, provider = AudioProvider.API.name),
                attempts = 1
            )
        }

        val active = newCapture(voice)
        voice.restore()
        assertEquals(VoiceInputPhase.RECORDING, voice.state(VoiceOrigin.CHAT).phase)
        assertEquals(active.recording.id, voice.state(VoiceOrigin.CHAT).recordingId)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)

        voice.markTranscribing(active.recording)
        voice.restore()
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
        assertEquals(active.recording.id, voice.state(VoiceOrigin.CHAT).recordingId)
        assertNull(voice.state(VoiceOrigin.CHAT).failure)
    }

    @Test
    fun `restore never overwrites an origin that becomes active between check and setFailure`() = runTest {
        val older = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(older).writeBytes(ByteArray(1024) { 6 })
        store.update(older.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.SERVER.name, provider = AudioProvider.API.name),
                attempts = 1
            )
        }

        // Test both RECORDING and TRANSCRIBING winning the race inside restore().
        for (targetPhase in listOf(VoiceInputPhase.RECORDING, VoiceInputPhase.TRANSCRIBING)) {
            val triggered = AtomicBoolean(false)
            val activeId = AtomicReference<String?>(null)
            val sawFailedAfterActive = AtomicBoolean(false)
            lateinit var voice: VoiceInputController
            val lookupHook: () -> com.gotcha.i18n.StringLookup = {
                // Runs after restore()'s pre-check passed and before setFailure().
                if (triggered.compareAndSet(false, true)) {
                    val active = voice.beginCapture(
                        origin = VoiceOrigin.CHAT,
                        provider = AudioProvider.API,
                        model = "whisper-1",
                        language = "en",
                        contentType = "audio/m4a"
                    )!!
                    activeId.set(active.recording.id)
                    if (targetPhase == VoiceInputPhase.TRANSCRIBING) {
                        voice.markTranscribing(active.recording)
                    }
                }
                application.stringLookup()
            }
            voice = VoiceInputController(
                store = store,
                settingsProvider = { settings },
                stringLookup = lookupHook,
                scope = this,
                restoreOnInit = false
            )
            voice.addListener { states ->
                if (activeId.get() != null && states[VoiceOrigin.CHAT]?.phase == VoiceInputPhase.FAILED) {
                    sawFailedAfterActive.set(true)
                }
            }

            voice.restore()

            assertTrue("race hook never ran for $targetPhase", triggered.get())
            assertFalse("restore must never emit FAILED after origin became $targetPhase", sawFailedAfterActive.get())
            assertEquals(targetPhase, voice.state(VoiceOrigin.CHAT).phase)
            assertEquals(activeId.get(), voice.state(VoiceOrigin.CHAT).recordingId)
            assertNull(voice.state(VoiceOrigin.CHAT).failure)
            activeId.get()?.let { voice.cancel(it) }
        }
    }

    @Test
    fun `concurrent restore and transcribing never deliver stale FAILED listener notification`() {
        val older = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(older).writeBytes(ByteArray(1024) { 7 })
        store.update(older.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.SERVER.name, provider = AudioProvider.API.name),
                attempts = 1
            )
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            repeat(50) {
                val voice = VoiceInputController(
                    store = store,
                    settingsProvider = { settings },
                    stringLookup = { application.stringLookup() },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    restoreOnInit = false
                )
                val sawTranscribing = AtomicBoolean(false)
                val sawFailedAfterTranscribing = AtomicBoolean(false)
                val lastUiTranscribing = AtomicBoolean(false)
                val lastUiFailure = AtomicReference<VoiceFailureUi?>(null)
                voice.addListener { states ->
                    val chat = states[VoiceOrigin.CHAT]
                    val transcribing = chat?.phase == VoiceInputPhase.TRANSCRIBING
                    val failure = chat?.failure
                    if (transcribing) {
                        sawTranscribing.set(true)
                    } else if (sawTranscribing.get() && failure != null) {
                        sawFailedAfterTranscribing.set(true)
                    }
                    lastUiTranscribing.set(transcribing)
                    lastUiFailure.set(failure)
                }

                val barrier = CyclicBarrier(2)
                val restoreFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    voice.restore()
                }
                barrier.await(5, TimeUnit.SECONDS)
                val active = voice.beginCapture(
                    origin = VoiceOrigin.CHAT,
                    provider = AudioProvider.API,
                    model = "whisper-1",
                    language = "en",
                    contentType = "audio/m4a"
                )!!
                voice.markTranscribing(active.recording)
                restoreFuture.get(5, TimeUnit.SECONDS)

                assertFalse("stale FAILED delivered after TRANSCRIBING", sawFailedAfterTranscribing.get())
                assertTrue("listener final state must remain TRANSCRIBING", lastUiTranscribing.get())
                assertNull("listener final state must have no failure", lastUiFailure.get())
                assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CHAT).phase)
                assertNull(voice.state(VoiceOrigin.CHAT).failure)
                voice.cancel(active.recording.id)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `beginRecognizer publishes STORAGE failure when store cannot create metadata`() = runTest {
        val blocker = File(root, "not_a_dir").apply {
            parentFile?.mkdirs()
            writeText("block mkdirs")
        }
        val failingStore = VoiceRecordingStore(application, blocker)
        val voice = VoiceInputController(
            store = failingStore,
            settingsProvider = { settings },
            stringLookup = { application.stringLookup() },
            scope = this,
            restoreOnInit = false
        )

        val recording = voice.beginRecognizer(
            origin = VoiceOrigin.CALL_HANDS_FREE,
            provider = AudioProvider.ANDROID,
            model = "android-speech-recognizer",
            language = "en-US"
        )

        assertNull(recording)
        val state = voice.state(VoiceOrigin.CALL_HANDS_FREE)
        assertEquals(VoiceInputPhase.FAILED, state.phase)
        assertNotNull(state.failure)
        assertTrue(state.failure!!.requiresReRecord)
        assertEquals(application.getString(com.gotcha.R.string.voice_error_storage), state.failure!!.message)
    }

    @Test
    fun `retry after changing URL and key on same provider sends new key only to current host`() {
        val oldServer = okhttp3.mockwebserver.MockWebServer().apply { start() }
        val newServer = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            newServer.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"text":"from new host"}""")
            )
            settings = Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = newServer.url("/v1").toString(),
                sttApiKey = "new-secret-key",
                sttApiModel = "new-whisper-model"
            )
            val voice = controller(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val capture = voice.beginCapture(
                origin = VoiceOrigin.CHAT,
                provider = AudioProvider.API,
                model = "old-whisper-model",
                language = "en",
                contentType = "audio/m4a",
                baseUrl = oldServer.url("/v1").toString()
            )!!
            capture.file.writeBytes(ByteArray(4096) { 2 })
            val recording = voice.markCaptured(capture, 1000)
            voice.fail(recording, SttFailures.of(SttFailureType.SERVER, application.stringLookup()))

            var delivered: String? = null
            assertTrue(voice.retry(recording.id, onResult = { delivered = it.getOrNull() }))

            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && delivered == null) {
                Thread.sleep(20)
            }

            assertEquals("from new host", delivered)
            assertEquals("old host must never receive the new API key", 0, oldServer.requestCount)
            assertEquals(1, newServer.requestCount)
            val request = newServer.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("Bearer new-secret-key", request.getHeader("Authorization"))
            val body = request.body.readUtf8()
            assertTrue("changed endpoint should use current model", body.contains("new-whisper-model"))
            assertFalse("changed endpoint must not send stale model", body.contains("old-whisper-model"))
            assertFalse(capture.file.exists())
        } finally {
            oldServer.shutdown()
            newServer.shutdown()
        }
    }

    @Test
    fun `retry on matching endpoint reuses recorded model with current key`() {
        val server = okhttp3.mockwebserver.MockWebServer().apply { start() }
        try {
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"text":"same endpoint"}""")
            )
            val endpoint = server.url("/v1").toString()
            settings = Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = endpoint,
                sttApiKey = "rotated-key",
                sttApiModel = "fallback-model"
            )
            val voice = controller(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val capture = voice.beginCapture(
                origin = VoiceOrigin.CHAT,
                provider = AudioProvider.API,
                model = "recorded-model",
                language = "en",
                contentType = "audio/m4a",
                baseUrl = endpoint.trimEnd('/')
            )!!
            capture.file.writeBytes(ByteArray(4096) { 5 })
            val recording = voice.markCaptured(capture, 1000)
            voice.fail(recording, SttFailures.of(SttFailureType.SERVER, application.stringLookup()))

            var delivered: String? = null
            assertTrue(voice.retry(recording.id, onResult = { delivered = it.getOrNull() }))

            val deadline = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < deadline && delivered == null) {
                Thread.sleep(20)
            }

            assertEquals("same endpoint", delivered)
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("Bearer rotated-key", request.getHeader("Authorization"))
            assertTrue(request.body.readUtf8().contains("recorded-model"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `restore recovers a TRANSCRIBED recording as pendingTranscript without deleting audio`() = runTest {
        val seed = store.create(
            origin = VoiceOrigin.BALL_PANEL,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(seed).writeBytes(ByteArray(2048) { 6 })
        store.update(seed.id) {
            it.copy(
                state = VoiceRecordingState.TRANSCRIBED,
                partialTranscript = "saved after panel closed"
            )
        }

        val voice = controller(this)

        val state = voice.state(VoiceOrigin.BALL_PANEL)
        assertEquals(VoiceInputPhase.IDLE, state.phase)
        assertNull(state.failure)
        assertEquals(seed.id, state.pendingTranscript?.recordingId)
        assertEquals("saved after panel closed", state.pendingTranscript?.text)
        assertTrue(store.audioFile(seed).isFile)

        voice.acknowledgeTranscript(seed.id)
        assertFalse(store.audioFile(seed).exists())
        assertNull(voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript)
    }

    @Test
    fun `cancel during defaultTranscriber upload aborts request quietly with no failure card`() {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val server = okhttp3.mockwebserver.MockWebServer().apply {
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): okhttp3.mockwebserver.MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return okhttp3.mockwebserver.MockResponse()
                        .setResponseCode(500)
                        .setBody("should be aborted")
                }
            }
            start()
        }
        try {
            settings = Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = server.url("/v1").toString(),
                sttApiKey = "test-key",
                sttApiModel = "whisper-1"
            )
            val voice = controller(CoroutineScope(SupervisorJob() + Dispatchers.Unconfined))
            val capture = newCapture(voice)
            val recording = voice.markCaptured(capture, 1000)
            voice.fail(recording, SttFailures.of(SttFailureType.SERVER, application.stringLookup()))

            assertTrue(voice.retry(recording.id))
            assertTrue("upload never reached server", arrived.await(5, TimeUnit.SECONDS))

            voice.cancel(recording.id)
            release.countDown()
            Thread.sleep(100)

            assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CHAT).phase)
            assertNull(voice.state(VoiceOrigin.CHAT).failure)
            assertFalse(capture.file.exists())
        } finally {
            release.countDown()
            server.shutdown()
        }
    }
}
