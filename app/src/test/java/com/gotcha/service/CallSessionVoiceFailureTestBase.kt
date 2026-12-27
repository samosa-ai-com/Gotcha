package com.gotcha.service

import android.app.Application
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.test.core.app.ApplicationProvider
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.SttEngine
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.SttFailures
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.stringLookup
import com.gotcha.testsupport.FakeAndroidKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/** Shared call controller and recording store setup for call voice failure test suites. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
abstract class CallSessionVoiceFailureTestBase {

    protected val application: Application = ApplicationProvider.getApplicationContext()
    protected lateinit var settingsRepository: SettingsRepository
    protected lateinit var root: File
    protected lateinit var store: VoiceRecordingStore
    protected lateinit var controller: CallSessionController
    protected lateinit var voice: VoiceInputController
    protected val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    protected var server: MockWebServer? = null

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

    protected fun installController() {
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
    protected fun liveFailedCall(origin: VoiceOrigin = VoiceOrigin.CALL_PTT): VoiceRecording {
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

    protected fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** A valid chat/STT/TTS config so [CallSessionController.startCall] can run. */
    protected fun apiSettings() = Settings(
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
    protected fun liveNoAudioFailure(origin: VoiceOrigin = VoiceOrigin.CALL_PTT): VoiceRecording {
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

    protected fun await(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return true
            Thread.sleep(20)
        }
        idle()
        return condition()
    }
}
