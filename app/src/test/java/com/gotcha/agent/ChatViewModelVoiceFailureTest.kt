package com.gotcha.agent

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.StoredFailure
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.audio.VoiceRecordingState
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.stringLookup
import com.gotcha.testsupport.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * The chat composer's half of the recovery contract: a failed recording is
 * visible in the UI state, Retry re-sends the same file through the configured
 * endpoint, Cancel is the only delete, and a partial transcript is not thrown
 * away. The recording belongs to the app-scoped controller, so it is seeded in
 * the durable store before the ViewModel exists — exactly the process-restart
 * case.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatViewModelVoiceFailureTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var root: File
    private lateinit var store: VoiceRecordingStore
    private lateinit var controller: VoiceInputController
    private lateinit var settingsRepository: SettingsRepository
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        FakeAndroidKeyStore.setUp()
        settingsRepository = SettingsRepository(application)
        root = File(application.filesDir, "voice_chat_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
        controller = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(controller)
    }

    @After
    fun tearDown() {
        VoiceInputController.resetForTests()
        root.deleteRecursively()
        server?.shutdown()
    }

    private fun seedFailed(
        origin: VoiceOrigin = VoiceOrigin.CHAT,
        partial: String = "",
        failure: SttFailureType = SttFailureType.SERVER
    ): VoiceRecording {
        val recording = store.create(
            origin = origin,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        store.audioFile(recording).writeBytes(ByteArray(4096) { 7 })
        val failed = store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(failure.name),
                partialTranscript = partial,
                attempts = 1
            )
        }!!
        // A fresh controller scans the store, like a new process would.
        controller = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(controller)
        return failed
    }

    private fun newViewModel(): ChatViewModel {
        val viewModel = ChatViewModel(application)
        idle()
        return viewModel
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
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
    fun `a failed recording left on disk shows a sticky failure with the audio kept`() {
        val recording = seedFailed()
        val viewModel = newViewModel()

        val failure = viewModel.uiState.value.voiceFailure
        assertNotNull("the failure must be visible after a restart", failure)
        assertEquals(recording.id, failure!!.recordingId)
        assertTrue("Retry is offered while the audio exists", failure.canRetry)
        assertFalse(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_retry_or_cancel),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
        assertTrue(store.audioFile(recording).isFile)
    }

    @Test
    fun `cancel deletes the saved recording and clears the card`() {
        val recording = seedFailed()
        val viewModel = newViewModel()
        assertNotNull(viewModel.uiState.value.voiceFailure)

        viewModel.cancelVoiceFailure()
        idle()

        assertNull(viewModel.uiState.value.voiceFailure)
        assertFalse(store.audioFile(recording).exists())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `a partial transcript survives and can be kept`() {
        val recording = seedFailed(partial = "half a sentence")
        val viewModel = newViewModel()

        val failure = viewModel.uiState.value.voiceFailure
        assertNotNull(failure)
        assertEquals("half a sentence", failure!!.partialTranscript)

        viewModel.usePartialVoiceTranscript()
        idle()

        assertEquals("half a sentence", viewModel.uiState.value.voiceTranscript)
        assertNull(viewModel.uiState.value.voiceFailure)
        assertFalse("using the partial text is a hand-off, so the audio goes", store.audioFile(recording).exists())
    }

    @Test
    fun `retry sends the same saved file and delivers the transcript`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"retried words"}"""))
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        val recording = seedFailed()
        val viewModel = newViewModel()

        viewModel.retryVoiceTranscription()
        assertTrue("the retry never delivered a transcript", await { viewModel.uiState.value.voiceTranscript != null })

        assertEquals("retried words", viewModel.uiState.value.voiceTranscript)
        assertNull(viewModel.uiState.value.voiceFailure)
        assertFalse("the confirmed hand-off deletes the audio", store.audioFile(recording).exists())
        val request = mock.takeRequest()
        assertTrue("the upload must carry the recording", request.body.size > 4096)
    }

    @Test
    fun `a failed retry keeps the card and the audio`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        mock.enqueue(MockResponse().setResponseCode(500).setBody("server down"))
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        val recording = seedFailed()
        val viewModel = newViewModel()

        viewModel.retryVoiceTranscription()
        assertTrue(
            "the failure must stay visible",
            await { viewModel.uiState.value.voiceFailure?.attempts == 2 }
        )

        assertNotNull(viewModel.uiState.value.voiceFailure)
        assertTrue(store.audioFile(recording).isFile)
        assertTrue(viewModel.uiState.value.voiceTranscript == null)
    }

    @Test
    fun `a recognizer failure offers re-record instead of retry`() {
        val recording = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.ANDROID,
            model = "android",
            language = "en-US",
            hasAudio = false
        )!!
        store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.NETWORK.name),
                partialTranscript = "what it heard"
            )
        }
        controller = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(controller)

        val viewModel = newViewModel()
        val failure = viewModel.uiState.value.voiceFailure
        assertNotNull(failure)
        assertFalse(failure!!.canRetry)
        assertTrue(failure.requiresReRecord)
        assertEquals(
            application.getString(com.gotcha.R.string.voice_error_try_again_or_cancel),
            failure.message
        )
        assertFalse(failure.message.contains('\n'))
        assertEquals("what it heard", failure.partialTranscript)
    }

    @Test
    fun `a zero-byte recording in chat shows empty-recording message without retry`() {
        val recording = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.EMPTY_AUDIO.name)
            )
        }
        controller = VoiceInputController(
            store = store,
            settingsProvider = { settingsRepository.load() },
            stringLookup = { application.stringLookup() },
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        VoiceInputController.installForTests(controller)

        val viewModel = newViewModel()
        val failure = viewModel.uiState.value.voiceFailure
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
    fun `retry sets isTranscribing while upload is in flight, ignores duplicate start, and clears on success`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger(0)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("""{"text":"retried words"}""")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        seedFailed()
        val viewModel = newViewModel()

        try {
            viewModel.retryVoiceTranscription()
            assertTrue("upload never started", arrived.await(5, TimeUnit.SECONDS))
            idle()

            assertTrue("isTranscribing must be true during retry upload", viewModel.uiState.value.isTranscribing)
            assertNull("failure card clears while retry runs", viewModel.uiState.value.voiceFailure)

            // Duplicate start and retry taps while transcribing must be ignored.
            viewModel.startListening()
            viewModel.retryVoiceTranscription()
            assertFalse(viewModel.uiState.value.isRecording)
            assertFalse(viewModel.uiState.value.isListening)
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
        }

        assertTrue("retry never delivered transcript", await { viewModel.uiState.value.voiceTranscript != null })
        assertFalse("isTranscribing must clear after success", viewModel.uiState.value.isTranscribing)
        assertEquals("retried words", viewModel.uiState.value.voiceTranscript)
        assertNull(viewModel.uiState.value.voiceFailure)
    }

    @Test
    fun `failed retry clears isTranscribing and restores the failure card`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(500).setBody("server down")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        val recording = seedFailed()
        val viewModel = newViewModel()

        try {
            viewModel.retryVoiceTranscription()
            assertTrue("upload never started", arrived.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(viewModel.uiState.value.isTranscribing)
        } finally {
            release.countDown()
        }

        assertTrue(await { viewModel.uiState.value.voiceFailure?.attempts == 2 })
        assertFalse("isTranscribing must clear after failure", viewModel.uiState.value.isTranscribing)
        assertNotNull(viewModel.uiState.value.voiceFailure)
        assertTrue(store.audioFile(recording).isFile)
    }

    @Test
    fun `cancel during retry clears isTranscribing and deletes the recording`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("""{"text":"late"}""")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        val recording = seedFailed()
        val viewModel = newViewModel()

        try {
            viewModel.retryVoiceTranscription()
            assertTrue("upload never started", arrived.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(viewModel.uiState.value.isTranscribing)

            viewModel.cancelVoiceFailure()
            idle()
        } finally {
            release.countDown()
        }

        assertFalse(viewModel.uiState.value.isTranscribing)
        assertNull(viewModel.uiState.value.voiceFailure)
        assertNull(viewModel.uiState.value.voiceTranscript)
        assertFalse(store.audioFile(recording).exists())
    }

    @Test
    fun `retry on a recovered recording shows isTranscribing until completion`() {
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody("""{"text":"recovered words"}""")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            Settings(
                sttProvider = AudioProvider.API,
                sttApiBaseUrl = mock.url("/v1").toString(),
                sttApiModel = "whisper-1"
            )
        )
        seedFailed(origin = VoiceOrigin.RECOVERED)
        val viewModel = newViewModel()
        assertNotNull(viewModel.uiState.value.voiceFailure)

        try {
            viewModel.retryVoiceTranscription()
            assertTrue("upload never started", arrived.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(viewModel.uiState.value.isTranscribing)
            assertNull(viewModel.uiState.value.voiceFailure)
        } finally {
            release.countDown()
        }

        assertTrue(await { viewModel.uiState.value.voiceTranscript == "recovered words" })
        assertFalse(viewModel.uiState.value.isTranscribing)
    }

    @Test
    fun `stopping Android recognizer sets isTranscribing until finalization completes`() {
        shadowOf(application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        settingsRepository.save(Settings(sttProvider = AudioProvider.ANDROID))
        val viewModel = newViewModel()

        viewModel.startListening()
        idle()
        val recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        recognizer.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        idle()
        assertTrue(viewModel.uiState.value.isListening)
        assertFalse(viewModel.uiState.value.isTranscribing)

        viewModel.stopRecording()
        idle()
        assertFalse(viewModel.uiState.value.isListening)
        assertTrue("finalizing Android dictation must set isTranscribing", viewModel.uiState.value.isTranscribing)

        val results = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("hello world"))
        }
        recognizer.triggerOnResults(results)
        assertTrue(await { viewModel.uiState.value.voiceTranscript == "hello world" })
        assertFalse("isTranscribing must clear after Android results", viewModel.uiState.value.isTranscribing)
        assertNull(viewModel.uiState.value.voiceFailure)
    }

    @Test
    fun `stopping Android recognizer clears isTranscribing on failure`() {
        shadowOf(application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        settingsRepository.save(Settings(sttProvider = AudioProvider.ANDROID))
        val viewModel = newViewModel()

        viewModel.startListening()
        idle()
        val recognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        recognizer.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        idle()

        viewModel.stopRecording()
        idle()
        assertTrue(viewModel.uiState.value.isTranscribing)

        recognizer.triggerOnError(SpeechRecognizer.ERROR_NO_MATCH)
        assertTrue(await { viewModel.uiState.value.voiceFailure != null })
        assertFalse("isTranscribing must clear after Android failure", viewModel.uiState.value.isTranscribing)
    }

    @Test
    fun `cancel during Android finalization and cleanAndroidTranscript publishes nothing`() {
        shadowOf(application).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mock = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    arrived.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse()
                        .setResponseCode(200)
                        .setBody("""{"choices":[{"message":{"content":"Cleaned words."}}]}""")
                }
            }
            start()
        }
        server = mock
        settingsRepository.save(
            Settings(
                provider = LlmProvider.OPENAI_COMPATIBLE,
                baseUrl = mock.url("/v1").toString(),
                apiKey = "test-key",
                model = "test-model",
                sttProvider = AudioProvider.ANDROID
            )
        )
        val viewModel = newViewModel()

        // Stage A: cancel while waiting for stopAndroidListeningResult().
        viewModel.startListening()
        idle()
        val firstRecognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        firstRecognizer.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        idle()
        viewModel.stopRecording()
        idle()
        assertTrue(viewModel.uiState.value.isTranscribing)

        viewModel.cancelVoiceFailure()
        idle()
        assertFalse(viewModel.uiState.value.isTranscribing)
        assertTrue(store.list().isEmpty())

        firstRecognizer.triggerOnResults(
            Bundle().apply {
                putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("stale raw"))
            }
        )
        firstRecognizer.triggerOnError(SpeechRecognizer.ERROR_NETWORK)
        idle()
        Thread.sleep(50)
        idle()
        assertNull(viewModel.uiState.value.voiceTranscript)
        assertNull(viewModel.uiState.value.voiceFailure)
        assertFalse(viewModel.uiState.value.isTranscribing)
        assertTrue(store.list().isEmpty())

        // Stage B: cancel while cleanAndroidTranscript is suspended on the LLM call.
        viewModel.startListening()
        idle()
        val secondRecognizer = shadowOf(ShadowSpeechRecognizer.getLatestSpeechRecognizer())
        secondRecognizer.triggerSupportError(SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT)
        idle()
        viewModel.stopRecording()
        idle()
        assertTrue(viewModel.uiState.value.isTranscribing)

        try {
            secondRecognizer.triggerOnResults(
                Bundle().apply {
                    putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("raw words"))
                }
            )
            assertTrue("cleanAndroidTranscript never hit the server", arrived.await(5, TimeUnit.SECONDS))
            idle()
            assertTrue(viewModel.uiState.value.isTranscribing)

            viewModel.cancelVoiceFailure()
            idle()
            assertFalse(viewModel.uiState.value.isTranscribing)
            assertNull(viewModel.uiState.value.voiceFailure)
            assertTrue(store.list().isEmpty())
        } finally {
            release.countDown()
        }

        Thread.sleep(100)
        idle()
        assertNull("cancelled finalization must not publish transcript", viewModel.uiState.value.voiceTranscript)
        assertNull("cancelled finalization must not restore failure", viewModel.uiState.value.voiceFailure)
        assertFalse(viewModel.uiState.value.isTranscribing)
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `concurrent restore notification never hides transcribing indicator or restores old failure`() {
        val older = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!
        store.audioFile(older).writeBytes(ByteArray(1024) { 8 })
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
                controller = VoiceInputController(
                    store = store,
                    settingsProvider = { settingsRepository.load() },
                    stringLookup = { application.stringLookup() },
                    scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                    restoreOnInit = false
                )
                VoiceInputController.installForTests(controller)
                val viewModel = newViewModel()
                val barrier = CyclicBarrier(2)
                val restoreFuture = executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    controller.restore()
                }
                barrier.await(5, TimeUnit.SECONDS)
                val active = controller.beginCapture(
                    origin = VoiceOrigin.CHAT,
                    provider = AudioProvider.API,
                    model = "whisper-1",
                    language = "en",
                    contentType = "audio/m4a"
                )!!
                controller.markTranscribing(active.recording)
                restoreFuture.get(5, TimeUnit.SECONDS)
                idle()

                assertTrue(
                    "composer indicator must remain transcribing",
                    viewModel.uiState.value.isTranscribing
                )
                assertNull(
                    "old failure must never replace active transcribing state",
                    viewModel.uiState.value.voiceFailure
                )
                controller.cancel(active.recording.id)
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
