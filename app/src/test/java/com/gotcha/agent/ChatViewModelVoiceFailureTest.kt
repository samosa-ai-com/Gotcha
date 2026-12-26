package com.gotcha.agent

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.StoredFailure
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.audio.VoiceRecordingState
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.stringLookup
import com.gotcha.testsupport.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.io.File
import java.util.UUID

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
        assertEquals("what it heard", failure.partialTranscript)
    }
}
