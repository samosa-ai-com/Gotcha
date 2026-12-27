package com.gotcha.audio

import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * TRANSCRIBING state transitions, startup restore races, retry endpoint scoping,
 * and upload cancellation split out of [VoiceInputControllerTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceInputControllerRestoreAndRetryTest : VoiceInputControllerTestBase() {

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
                override fun dispatch(
                    request: okhttp3.mockwebserver.RecordedRequest
                ): okhttp3.mockwebserver.MockResponse {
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
