package com.gotcha.service

import android.app.Application
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.gotcha.agent.MessageKind
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.ListenResult
import com.gotcha.audio.SttEngine
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.SttFailures
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceInputPhase
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.stringLookup
import com.gotcha.testsupport.FakeAndroidKeyStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Call-window side of the recovery contract: a failed push-to-talk recording
 * stays visible (no auto-hide), Retry re-sends the same file, Cancel deletes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallSessionVoiceFailureTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var root: File
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: CallSessionController
    private lateinit var voice: VoiceInputController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        FakeAndroidKeyStore.setUp()
        shadowOf(application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        settingsRepository = SettingsRepository(application)
        root = File(application.filesDir, "voice_call_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
    }

    @After
    fun tearDown() {
        VoiceInputController.resetForTests()
        root.deleteRecursively()
        server?.shutdown()
    }

    private fun installController() {
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = SttEngine(application),
            ttsEngine = TtsEngine(application)
        )
    }

    /**
     * A failed push-to-talk recording created through the *installed*
     * controller, exactly like the call window does. A call sidecar sitting on
     * disk when the controller starts is a recovered call and belongs to the
     * chat now, so seeding one before [installController] would test the wrong
     * path.
     */
    private fun liveFailedCall(origin: VoiceOrigin = VoiceOrigin.CALL_PTT): VoiceRecording {
        val capture = voice.beginCapture(
            origin = origin,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(4096) { 9 })
        val recording = voice.markCaptured(capture, 1200)
        voice.fail(recording, SttFailures.of(SttFailureType.SERVER, application.stringLookup()))
        return store.load(recording.id)!!
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** A valid chat/STT/TTS config so [CallSessionController.startCall] can run. */
    private fun apiSettings() = Settings(
        provider = LlmProvider.OPENAI_COMPATIBLE,
        baseUrl = "https://api.openai.com/v1",
        apiKey = "llm-key",
        sttProvider = AudioProvider.API,
        sttApiBaseUrl = "https://api.openai.com/v1",
        sttApiModel = "whisper-1",
        ttsProvider = AudioProvider.API,
        ttsApiBaseUrl = "https://api.openai.com/v1",
        ttsApiModel = "tts-1"
    )

    /** A live recognizer failure: no audio to send back, only what it already heard. */
    private fun liveNoAudioFailure(origin: VoiceOrigin = VoiceOrigin.CALL_PTT): VoiceRecording {
        val recording = voice.beginRecognizer(
            origin = origin,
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
            partial = "half heard"
        )
        return store.load(recording.id)!!
    }

    private fun await(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return true
            Thread.sleep(20)
        }
        idle()
        return condition()
    }

    @Test
    fun `a failed push-to-talk recording is visible with a retryable failure`() {
        installController()
        liveFailedCall()

        val failure = controller.currentVoiceFailure()
        assertNotNull("a failed call recording must stay on screen", failure)
        assertEquals(VoiceOrigin.CALL_PTT, failure!!.origin)
        assertTrue(failure.canRetry)
        assertFalse(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_retry_or_cancel),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
    }

    @Test
    fun `cancel deletes the call recording`() {
        installController()
        val recording = liveFailedCall()

        controller.cancelVoiceFailure()

        assertNull(controller.currentVoiceFailure())
        assertFalse(store.audioFile(recording).exists())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `retry re-transcribes the same saved call audio`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"call retried"}"""))
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        installController()
        val recording = liveFailedCall()

        controller.retryVoiceTranscription()

        assertTrue(
            "the retried transcript never reached the call",
            await { controller.transcript.value.any { it.kind == MessageKind.USER && it.text == "call retried" } }
        )
        assertFalse(store.audioFile(recording).exists())
        assertNull(controller.currentVoiceFailure())
        val request = mock.takeRequest()
        assertTrue(request.body.size > 4096)
    }

    @Test
    fun `ending a call hands a no-audio failure to the chat instead of deleting it`() {
        settingsRepository.save(apiSettings())
        installController()
        val recording = liveNoAudioFailure()
        assertTrue(controller.startCall())
        assertNotNull(controller.currentVoiceFailure())

        controller.endCall()
        idle()

        assertNull("the call window is gone, so its card must move", controller.currentVoiceFailure())
        assertTrue("only Cancel may delete a recording", store.load(recording.id) != null)
        val chat = voice.state(VoiceOrigin.CHAT)
        assertEquals(recording.id, chat.failure?.recordingId)
        assertEquals("half heard", chat.failure?.partialTranscript)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_try_again_or_cancel),
            chat.failure?.message
        )
        assertFalse(chat.failure!!.message.contains('\n'))
        assertTrue("Retry now means re-record, not a file", chat.failure!!.requiresReRecord)
    }

    @Test
    fun `ending a call hands in-flight push-to-talk audio to the chat`() {
        settingsRepository.save(apiSettings())
        installController()
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(4096) { 5 })
        assertTrue(controller.startCall())

        controller.endCall()
        idle()

        assertTrue("ending a call must not drop the mic audio", capture.file.isFile)
        val chat = voice.state(VoiceOrigin.CHAT)
        assertEquals(capture.recording.id, chat.failure?.recordingId)
        assertTrue(chat.failure!!.canRetry)
        assertNull(controller.currentVoiceFailure())
    }

    @Test
    fun `a stale mic error does not block or leak into the next call`() {
        settingsRepository.save(apiSettings())
        installController()
        voice.failWithoutRecording(
            VoiceOrigin.CALL_PTT,
            SttFailures.of(SttFailureType.AUDIO, application.stringLookup())
        )
        assertNotNull(controller.currentVoiceFailure())

        assertTrue(controller.startCall())

        assertNull("a blank-recording error is stale UI state", controller.currentVoiceFailure())
    }

    @Test
    fun `interrupting the agent keeps the pending recording`() {
        settingsRepository.save(apiSettings())
        installController()
        val recording = liveFailedCall()
        assertTrue(controller.startCall())

        controller.stopAgent()
        idle()

        assertTrue(store.audioFile(recording).isFile)
        assertNotNull(controller.currentVoiceFailure())
    }

    @Test
    fun `using the partial text inserts it and releases the recording`() {
        settingsRepository.save(apiSettings())
        installController()
        val recording = liveNoAudioFailure()
        assertTrue(controller.startCall())

        controller.usePartialVoiceTranscript()
        assertTrue(
            "the partial text never reached the call transcript",
            await {
                controller.transcript.value.any {
                    it.kind == MessageKind.USER && it.text.startsWith("half heard")
                }
            }
        )
        assertNull(controller.currentVoiceFailure())
        assertTrue(store.list().isEmpty())
        assertFalse(store.sidecarFile(recording).exists())
    }

    @Test
    fun `a wake-word call and the ball button are refused while the panel is dictating`() {
        settingsRepository.save(apiSettings())
        installController()
        val capture = voice.beginCapture(
            origin = VoiceOrigin.BALL_PANEL,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        capture.file.writeBytes(ByteArray(4096) { 3 })
        var error: String? = null
        controller.onError = { error = it }

        assertFalse("the shared mic is busy", controller.startWakeWordCall())
        assertEquals(application.getString(com.gotcha.R.string.voice_mic_in_use_panel), error)
        assertFalse(controller.isActive())
        assertTrue("the panel recording must survive", capture.file.isFile)
        assertEquals(VoiceInputPhase.RECORDING, voice.state(VoiceOrigin.BALL_PANEL).phase)

        // The ball's call button goes through the same guard.
        error = null
        assertFalse(controller.startCall())
        assertEquals(application.getString(com.gotcha.R.string.voice_mic_in_use_panel), error)
        assertFalse(controller.isActive())

        // Once the panel is done, calls start normally again.
        voice.cancel(capture.recording.id)
        assertTrue(controller.startCall())
        controller.endCall()
    }

    @Test
    fun `a hands-free call records the endpoint for retry`() {
        settingsRepository.save(apiSettings())
        installController()
        assertTrue(controller.startWakeWordCall())

        var handsFree: VoiceRecording? = null
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline && handsFree == null) {
            shadowOf(Looper.getMainLooper())
                .idleFor(java.time.Duration.ofMillis(200))
            handsFree = store.list().firstOrNull { it.origin == VoiceOrigin.CALL_HANDS_FREE }
        }

        assertNotNull("the hands-free loop never opened a recording", handsFree)
        assertEquals("https://api.openai.com/v1", handsFree!!.baseUrl)
        controller.endCall()
    }

    @Test
    fun `a hands-free failure is shown too`() {
        installController()
        liveFailedCall(origin = VoiceOrigin.CALL_HANDS_FREE)

        val failure = controller.currentVoiceFailure()
        assertNotNull(failure)
        assertEquals(VoiceOrigin.CALL_HANDS_FREE, failure!!.origin)
        assertTrue(failure.canRetry)
        assertFalse(failure.message.contains('\n'))
    }

    @Test
    fun `an empty call recording shows empty-recording wording without claiming retry`() {
        installController()
        val capture = voice.beginCapture(
            origin = VoiceOrigin.CALL_PTT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        voice.fail(
            capture.recording,
            SttFailures.of(SttFailureType.EMPTY_AUDIO, application.stringLookup())
        )

        val failure = controller.currentVoiceFailure()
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
    fun `retry sets isVoiceTranscribing while upload is in flight, blocks startMic, and clears on success`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("""{"text":"call retried"}""")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            apiSettings().copy(sttApiBaseUrl = mock.url("/v1").toString())
        )
        installController()
        assertTrue(controller.startCall())
        liveFailedCall()

        try {
            controller.retryVoiceTranscription()
            assertTrue("upload never started", arrived.await(5, TimeUnit.SECONDS))
            idle()

            assertTrue(controller.isVoiceTranscribing.value)
            assertNull(controller.currentVoiceFailure())

            // Starting a second mic recording while transcribing must be blocked.
            controller.startMic()
            assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CALL_PTT).phase)
            assertEquals(1, store.list().size)
        } finally {
            release.countDown()
        }

        assertTrue(
            await { controller.transcript.value.any { it.kind == MessageKind.USER && it.text == "call retried" } }
        )
        assertFalse(controller.isVoiceTranscribing.value)
        controller.endCall()
    }

    @Test
    fun `failed retry and cancel clear isVoiceTranscribing`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(500).setBody("down")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            apiSettings().copy(sttApiBaseUrl = mock.url("/v1").toString())
        )
        installController()
        val recording = liveFailedCall()

        try {
            controller.retryVoiceTranscription()
            assertTrue(arrived.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(controller.isVoiceTranscribing.value)
        } finally {
            release.countDown()
        }

        assertTrue(await { controller.currentVoiceFailure()?.attempts == 1 })
        assertFalse(controller.isVoiceTranscribing.value)
        assertTrue(store.audioFile(recording).isFile)

        controller.cancelVoiceFailure()
        idle()
        assertFalse(controller.isVoiceTranscribing.value)
        assertNull(controller.currentVoiceFailure())
        assertFalse(store.audioFile(recording).exists())
    }

    @Test
    fun `stopMic on Android recognizer transitions through isVoiceTranscribing and clears on failure`() {
        settingsRepository.save(apiSettings().copy(sttProvider = AudioProvider.ANDROID))
        installController()
        assertTrue(controller.startCall())
        // Advance past greeting so startMic runs and transitions to LISTENING.
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && controller.state.value != CallState.LISTENING) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        }
        assertEquals(CallState.LISTENING, controller.state.value)
        val recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        recognizer.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        idle()

        controller.stopMic()
        idle()
        assertTrue("stopMic must mark CALL_PTT as transcribing", controller.isVoiceTranscribing.value)

        recognizer.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        assertTrue(await { controller.currentVoiceFailure() != null })
        assertFalse(controller.isVoiceTranscribing.value)
        controller.endCall()
    }

    @Test
    fun `hands-free API upload sets isVoiceTranscribing after VAD and clears on success and failure`() {
        val spiedStt = spyk(SttEngine(application))
        val vadDone = CompletableDeferred<Unit>()
        val uploadDone = CompletableDeferred<ListenResult>()
        val targetFiles = mutableListOf<File>()
        coEvery {
            spiedStt.listenForUtterance(
                provider = AudioProvider.API,
                model = any(),
                language = any(),
                silenceTimeoutMs = any(),
                targetWav = any(),
                onUploadStart = any()
            )
        } coAnswers {
            val target = arg<File?>(4)!!
            targetFiles += target
            target.writeBytes(ByteArray(2048) { 4 })
            val onUploadStart = arg<() -> Unit>(5)
            vadDone.await()
            onUploadStart()
            uploadDone.await()
        }

        settingsRepository.save(apiSettings())
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        fun awaitMain(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && !condition()) {
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                if (condition()) return true
                Thread.sleep(10)
            }
            idle()
            return condition()
        }

        assertTrue(controller.startWakeWordCall())
        assertTrue(awaitMain { controller.state.value == CallState.LISTENING })
        assertFalse("VAD recording must not look like transcribing", controller.isVoiceTranscribing.value)

        vadDone.complete(Unit)
        assertTrue(awaitMain { controller.isVoiceTranscribing.value })
        assertEquals(CallState.THINKING, controller.state.value)
        assertEquals(VoiceInputPhase.TRANSCRIBING, voice.state(VoiceOrigin.CALL_HANDS_FREE).phase)

        uploadDone.complete(ListenResult(text = "hands free words", audioCaptured = true))
        assertTrue(
            awaitMain { controller.transcript.value.any { it.kind == MessageKind.USER && it.text == "hands free words" } }
        )
        assertFalse(controller.isVoiceTranscribing.value)
        assertNull(controller.currentVoiceFailure())
        controller.endCall()
        assertTrue(awaitMain { controller.state.value == CallState.IDLE })

        // Now verify the failure path clears isVoiceTranscribing and preserves the WAV.
        val failVadDone = CompletableDeferred<Unit>()
        val failUploadDone = CompletableDeferred<ListenResult>()
        coEvery {
            spiedStt.listenForUtterance(
                provider = AudioProvider.API,
                model = any(),
                language = any(),
                silenceTimeoutMs = any(),
                targetWav = any(),
                onUploadStart = any()
            )
        } coAnswers {
            val target = arg<File?>(4)!!
            targetFiles += target
            target.writeBytes(ByteArray(2048) { 8 })
            val onUploadStart = arg<() -> Unit>(5)
            failVadDone.await()
            onUploadStart()
            failUploadDone.await()
        }

        assertTrue(controller.startWakeWordCall())
        assertTrue(awaitMain { controller.state.value == CallState.LISTENING })
        assertFalse(controller.isVoiceTranscribing.value)

        failVadDone.complete(Unit)
        assertTrue(awaitMain { controller.isVoiceTranscribing.value })
        assertEquals(CallState.THINKING, controller.state.value)

        failUploadDone.complete(
            ListenResult(
                failure = SttFailures.of(SttFailureType.SERVER, application.stringLookup()),
                audioCaptured = true
            )
        )
        assertTrue(awaitMain { controller.currentVoiceFailure() != null })
        assertFalse(controller.isVoiceTranscribing.value)
        assertEquals(VoiceOrigin.CALL_HANDS_FREE, controller.currentVoiceFailure()?.origin)
        assertTrue(controller.currentVoiceFailure()?.canRetry == true)
        assertTrue(targetFiles.last().isFile)
        controller.endCall()
    }

    @Test
    fun `hands-free onUploadStart from IO racing endCall never leaves TRANSCRIBING stuck`() {
        settingsRepository.save(apiSettings())
        val executor = Executors.newSingleThreadExecutor()
        try {
            repeat(25) {
                val spiedStt = spyk(SttEngine(application))
                val uploadCallback = CompletableDeferred<() -> Unit>()
                val releaseListen = CompletableDeferred<ListenResult>()
                coEvery {
                    spiedStt.listenForUtterance(
                        provider = AudioProvider.API,
                        model = any(),
                        language = any(),
                        silenceTimeoutMs = any(),
                        targetWav = any(),
                        onUploadStart = any()
                    )
                } coAnswers {
                    val target = arg<File?>(4)!!
                    target.writeBytes(ByteArray(2048) { 6 })
                    uploadCallback.complete(arg(5))
                    releaseListen.await()
                }
                voice = VoiceInputController(
                    store = store,
                    settingsProvider = { settingsRepository.load() },
                    stringLookup = { application.stringLookup() },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                )
                VoiceInputController.installForTests(voice)
                controller = CallSessionController(
                    appContext = application,
                    scope = scope,
                    settingsRepository = settingsRepository,
                    sttEngine = spiedStt,
                    ttsEngine = TtsEngine(application)
                )

                assertTrue(controller.startWakeWordCall())
                val deadline = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < deadline && !uploadCallback.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                }
                assertTrue("onUploadStart callback was never captured", uploadCallback.isCompleted)
                val onUploadStart = uploadCallback.getCompleted()

                // Release endCall() and the IO-thread onUploadStart() simultaneously.
                val barrier = CyclicBarrier(2)
                val ioDone = CountDownLatch(1)
                executor.execute {
                    try {
                        barrier.await(5, TimeUnit.SECONDS)
                        onUploadStart()
                    } finally {
                        ioDone.countDown()
                    }
                }
                barrier.await(5, TimeUnit.SECONDS)
                controller.endCall()
                assertTrue(ioDone.await(5, TimeUnit.SECONDS))
                releaseListen.complete(
                    ListenResult(
                        failure = SttFailures.of(SttFailureType.CANCELLED, application.stringLookup()),
                        audioCaptured = true
                    )
                )
                val endDeadline = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < endDeadline && controller.state.value != CallState.IDLE) {
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
                }
                idle()

                assertEquals(CallState.IDLE, controller.state.value)
                assertEquals(
                    "ended call must never remain TRANSCRIBING",
                    VoiceInputPhase.IDLE,
                    voice.state(VoiceOrigin.CALL_HANDS_FREE).phase
                )
                assertFalse(controller.isVoiceTranscribing.value)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `stopAgent during in-flight hands-free upload ignores late result and keeps recording in chat`() {
        val spiedStt = spyk(SttEngine(application))
        val uploadStarted = CompletableDeferred<Unit>()
        val uploadResult = CompletableDeferred<ListenResult>()
        val lateHandlerFinished = CompletableDeferred<Unit>()
        var capturedWav: File? = null
        coEvery {
            spiedStt.listenForUtterance(
                provider = AudioProvider.API,
                model = any(),
                language = any(),
                silenceTimeoutMs = any(),
                targetWav = any(),
                onUploadStart = any()
            )
        } coAnswers {
            val target = arg<File?>(4)!!
            capturedWav = target
            target.writeBytes(ByteArray(2048) { 9 })
            arg<() -> Unit>(5).invoke()
            uploadStarted.complete(Unit)
            // Keep running even after job cancellation so the ownership guard
            // after listenForUtterance returns is genuinely exercised.
            try {
                withContext(NonCancellable) {
                    uploadResult.await()
                }
            } finally {
                lateHandlerFinished.complete(Unit)
            }
        }

        settingsRepository.save(apiSettings())
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        assertTrue(controller.startWakeWordCall())
        val startDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < startDeadline && !uploadStarted.isCompleted) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        }
        assertTrue(uploadStarted.isCompleted)
        idle()
        val recordingId = voice.state(VoiceOrigin.CALL_HANDS_FREE).recordingId!!
        assertEquals(CallState.THINKING, controller.state.value)
        assertTrue(controller.isVoiceTranscribing.value)

        controller.stopAgent()
        idle()
        assertEquals(CallState.READY, controller.state.value)
        assertFalse(controller.isVoiceTranscribing.value)
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CALL_HANDS_FREE).phase)
        assertEquals(VoiceOrigin.CHAT, store.load(recordingId)?.origin)
        assertEquals(recordingId, voice.state(VoiceOrigin.CHAT).failure?.recordingId)
        assertTrue(capturedWav!!.isFile)

        // Deliver a late successful upload result after stopAgent() detached the recording.
        uploadResult.complete(ListenResult(text = "late hands free words", audioCaptured = true))
        val finishDeadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < finishDeadline && !lateHandlerFinished.isCompleted) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        }
        idle()
        Thread.sleep(50)
        idle()

        assertTrue(
            "late result must not start a turn or add a user transcript (got ${controller.transcript.value})",
            controller.transcript.value.none { it.kind == MessageKind.USER }
        )
        assertEquals(CallState.READY, controller.state.value)
        assertFalse(controller.isVoiceTranscribing.value)
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.CALL_HANDS_FREE).phase)
        assertEquals(VoiceOrigin.CHAT, store.load(recordingId)?.origin)
        assertTrue("recording handed to chat must survive", capturedWav!!.isFile)
        assertEquals(recordingId, voice.state(VoiceOrigin.CHAT).failure?.recordingId)
        assertTrue(voice.state(VoiceOrigin.CHAT).failure?.canRetry == true)
        controller.endCall()
    }

    @Test
    fun `hands-free Android call returns to READY with failure when beginRecognizer returns null`() {
        val blocker = File(root, "not_a_dir").apply {
            parentFile?.mkdirs()
            writeText("block mkdirs")
        }
        val failingStore = VoiceRecordingStore(application, blocker)
        val spiedStt = spyk(SttEngine(application))
        settingsRepository.save(apiSettings().copy(sttProvider = AudioProvider.ANDROID))
        voice = VoiceInputController(
            store = failingStore,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            restoreOnInit = false
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        assertTrue(controller.startWakeWordCall())
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && controller.currentVoiceFailure() == null) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
        }
        idle()

        assertEquals("call must leave LISTENING when beginRecognizer fails", CallState.READY, controller.state.value)
        assertFalse(controller.isVoiceTranscribing.value)
        val failure = controller.currentVoiceFailure()
        assertNotNull("storage failure must be surfaced", failure)
        assertEquals(VoiceOrigin.CALL_HANDS_FREE, failure!!.origin)
        assertTrue(failure.requiresReRecord)
        assertEquals(application.getString(com.gotcha.R.string.voice_error_storage), failure.message)
        coVerify(exactly = 0) {
            spiedStt.listenForUtterance(any(), any(), any(), any(), any(), any())
        }
        controller.endCall()
    }

    @Test
    fun `stopAgent during stopMic API transcription cancels upload, ignores late success, and stays READY`() {
        val spiedStt = spyk(SttEngine(application))
        val uploadStarted = CompletableDeferred<Unit>()
        val uploadResult = CompletableDeferred<Result<String>>()
        val handlerFinished = CompletableDeferred<Unit>()
        var capturedFile: File? = null
        coEvery { spiedStt.startRecording(any()) } answers {
            capturedFile = arg(0)
            capturedFile!!.writeBytes(ByteArray(4096) { 3 })
            true
        }
        coEvery { spiedStt.stopRecording() } answers {
            com.gotcha.audio.RecordingStop(capturedFile, null, 1200L)
        }
        coEvery { spiedStt.transcribeApi(any(), any(), any(), any()) } coAnswers {
            uploadStarted.complete(Unit)
            try {
                withContext(NonCancellable) { uploadResult.await() }
            } finally {
                handlerFinished.complete(Unit)
            }
        }

        settingsRepository.save(apiSettings())
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.LISTENING })
        controller.stopMic()
        assertTrue(await { uploadStarted.isCompleted })
        assertEquals(CallState.THINKING, controller.state.value)
        assertTrue(controller.isVoiceTranscribing.value)
        val recordingId = voice.state(VoiceOrigin.CALL_PTT).recordingId!!

        controller.stopAgent()
        idle()
        assertEquals(CallState.READY, controller.state.value)
        assertFalse(controller.isVoiceTranscribing.value)
        assertEquals(VoiceOrigin.CHAT, store.load(recordingId)?.origin)
        assertTrue(capturedFile!!.isFile)

        uploadResult.complete(Result.success("late stopMic words"))
        assertTrue(await { handlerFinished.isCompleted })
        Thread.sleep(50)
        idle()

        assertEquals(CallState.READY, controller.state.value)
        assertTrue(
            "late stopMic transcript must not start a turn (${controller.transcript.value})",
            controller.transcript.value.none { it.kind == MessageKind.USER }
        )
        assertTrue(capturedFile!!.isFile)
        controller.endCall()
    }

    @Test
    fun `endCall during stopMic API transcription ignores late success and stays IDLE`() {
        val spiedStt = spyk(SttEngine(application))
        val uploadStarted = CompletableDeferred<Unit>()
        val uploadResult = CompletableDeferred<Result<String>>()
        val handlerFinished = CompletableDeferred<Unit>()
        var capturedFile: File? = null
        coEvery { spiedStt.startRecording(any()) } answers {
            capturedFile = arg(0)
            capturedFile!!.writeBytes(ByteArray(4096) { 4 })
            true
        }
        coEvery { spiedStt.stopRecording() } answers {
            com.gotcha.audio.RecordingStop(capturedFile, null, 1200L)
        }
        coEvery { spiedStt.transcribeApi(any(), any(), any(), any()) } coAnswers {
            uploadStarted.complete(Unit)
            try {
                withContext(NonCancellable) { uploadResult.await() }
            } finally {
                handlerFinished.complete(Unit)
            }
        }

        settingsRepository.save(apiSettings())
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.LISTENING })
        controller.stopMic()
        assertTrue(await { uploadStarted.isCompleted })

        controller.endCall()
        assertTrue(await { controller.state.value == CallState.IDLE })

        uploadResult.complete(Result.success("late after endCall"))
        assertTrue(await { handlerFinished.isCompleted })
        Thread.sleep(50)
        idle()

        assertEquals(CallState.IDLE, controller.state.value)
        assertTrue(controller.transcript.value.none { it.kind == MessageKind.USER })
        assertTrue(capturedFile!!.isFile)
    }

    @Test
    fun `stopAgent and endCall during retry API transcription ignore late success and keep state`() {
        val arrivedStop = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val mockStop = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrivedStop.countDown()
                    releaseStop.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("""{"text":"late retry after stop"}""")
                }
            }
            start()
        }
        server = mockStop
        settingsRepository.save(apiSettings().copy(sttApiBaseUrl = mockStop.url("/v1").toString()))
        installController()
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.LISTENING })
        // Cancel initial mic capture by stopping agent to get back to READY cleanly.
        controller.stopAgent()
        idle()
        val recording = liveFailedCall()

        try {
            controller.retryVoiceTranscription()
            assertTrue("retry upload never reached server", arrivedStop.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(controller.isVoiceTranscribing.value)

            controller.stopAgent()
            idle()
            assertEquals(CallState.READY, controller.state.value)
            assertFalse(controller.isVoiceTranscribing.value)
            assertEquals(VoiceOrigin.CHAT, store.load(recording.id)?.origin)
        } finally {
            releaseStop.countDown()
        }
        Thread.sleep(100)
        idle()
        assertEquals(CallState.READY, controller.state.value)
        assertTrue(controller.transcript.value.none { it.kind == MessageKind.USER })
        assertTrue(store.audioFile(recording).isFile)

        // Repeat for endCall during retry API transcription.
        val arrivedEnd = CountDownLatch(1)
        val releaseEnd = CountDownLatch(1)
        mockStop.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                arrivedEnd.countDown()
                releaseEnd.await(5, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"text":"late retry after end"}""")
            }
        }
        val second = liveFailedCall()
        try {
            controller.retryVoiceTranscription()
            assertTrue("second retry upload never reached server", arrivedEnd.await(5, TimeUnit.SECONDS))
            idle()
            controller.endCall()
            assertTrue(await { controller.state.value == CallState.IDLE })
        } finally {
            releaseEnd.countDown()
        }
        Thread.sleep(100)
        idle()
        assertEquals(CallState.IDLE, controller.state.value)
        assertTrue(controller.transcript.value.none { it.kind == MessageKind.USER })
        assertTrue(store.audioFile(second).isFile)
    }

    @Test
    fun `stopAgent cancels queued finishTurn scheduled after stopMic API transcription success`() {
        val spiedStt = spyk(SttEngine(application))
        var capturedFile: File? = null
        coEvery { spiedStt.startRecording(any()) } answers {
            capturedFile = arg(0)
            capturedFile!!.writeBytes(ByteArray(4096) { 7 })
            true
        }
        coEvery { spiedStt.stopRecording() } answers {
            com.gotcha.audio.RecordingStop(capturedFile, null, 1200L)
        }
        var transcribed = false
        coEvery { spiedStt.transcribeApi(any(), any(), any(), any()) } answers {
            transcribed = true
            Result.success("queued turn")
        }

        settingsRepository.save(apiSettings())
        voice = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(voice)
        controller = CallSessionController(
            appContext = application,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = spiedStt,
            ttsEngine = TtsEngine(application)
        )

        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.LISTENING })
        // In Robolectric's paused main looper, running the stopMic task executes
        // transcribeApi synchronously on Unconfined and queues finishTurn on Main
        // without running finishTurn yet.
        controller.stopMic()
        val deadline = System.currentTimeMillis() + 2_000
        while (!transcribed && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).runOneTask()
        }
        assertTrue("transcribeApi must finish and queue finishTurn before stopAgent", transcribed)
        assertTrue("audio must be acked when finishTurn is queued", store.list().isEmpty())
        controller.stopAgent() // cancels the tracked currentTurnJob before finishTurn executes
        idle()
        Thread.sleep(50)
        idle()

        assertEquals(CallState.READY, controller.state.value)
        assertTrue(
            "queued finishTurn must be cancelled by stopAgent (${controller.transcript.value})",
            controller.transcript.value.none { it.kind == MessageKind.USER }
        )
        controller.endCall()
    }
}
