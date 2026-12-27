package com.gotcha.agent

import android.app.Application
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.TtsFailureTest
import com.gotcha.audio.TtsFailureType
import com.gotcha.audio.VoiceTestResult
import com.gotcha.data.ChatSession
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.Language
import com.gotcha.testsupport.FakeAndroidKeyStore
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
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
import org.robolectric.shadows.ShadowTextToSpeech
import java.lang.reflect.Field
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatViewModelTtsFailureTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var viewModel: ChatViewModel
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        ShadowTextToSpeech.reset()
        ShadowTextToSpeech.addLanguageAvailability(Language.ENGLISH.locale)
        FakeAndroidKeyStore.setUp()
        settingsRepo = SettingsRepository(app)
        settingsRepo.save(
            Settings(
                provider = LlmProvider.OPENAI_COMPATIBLE,
                baseUrl = "https://api.openai.com/v1",
                apiKey = "test-key",
                ttsProvider = AudioProvider.ANDROID,
                autoReadReplies = true
            )
        )
        viewModel = ChatViewModel(app)
    }

    @After
    fun tearDown() {
        viewModel.stopSpeaking()
        ShadowTextToSpeech.reset()
        server?.shutdown()
    }

    private fun await(timeoutMs: Long = 5_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return true
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    private fun saveAndRefresh(transform: (Settings) -> Settings) {
        settingsRepo.save(transform(settingsRepo.load()))
        viewModel.runner.refreshSettings()
    }

    @Test
    fun `explicit speak with disabled provider shows inline failure banner without marking transcript failed`() {
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE) }
        val beforeTranscript = viewModel.uiState.value.messages

        viewModel.speak("Hello user")

        val failure = viewModel.uiState.value.ttsFailure
        assertNotNull(failure)
        assertEquals(TtsFailureType.DISABLED, failure!!.type)
        assertTrue(failure.showSettings)
        assertEquals("Hello user", failure.text)
        assertFalse(viewModel.uiState.value.isSpeaking)
        assertEquals("TTS failure must never add an ERROR bubble", beforeTranscript, viewModel.uiState.value.messages)

        val firstAttempt = failure.attemptId
        viewModel.speak("Hello user")
        val secondAttempt = viewModel.uiState.value.ttsFailure!!.attemptId
        assertTrue("every explicit speak tap must emit feedback", secondAttempt > firstAttempt)

        viewModel.dismissTtsFailure()
        assertNull(viewModel.uiState.value.ttsFailure)
    }

    @Test
    fun `auto-read failure dedupes until config changes, explicit speak bypasses dedupe, and retry clears on success`() {
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE, autoReadReplies = true) }

        viewModel.runner.onAssistantReply("First reply")
        val first = viewModel.uiState.value.ttsFailure
        assertNotNull(first)
        assertEquals(TtsFailureType.DISABLED, first!!.type)

        // Repeated auto-read failure with identical config is deduped.
        viewModel.dismissTtsFailure()
        viewModel.runner.onAssistantReply("Second reply")
        assertNull("duplicate auto-read failure should be deduped", viewModel.uiState.value.ttsFailure)

        // Explicit Speak bypasses dedupe immediately.
        viewModel.speak("Second reply")
        assertNotNull(viewModel.uiState.value.ttsFailure)
        assertEquals("Second reply", viewModel.uiState.value.ttsFailure!!.text)

        // Config change resets dedupe so auto-read surfaces failure again.
        viewModel.dismissTtsFailure()
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.API, ttsApiBaseUrl = "", ttsApiModel = "") }
        viewModel.runner.onAssistantReply("Third reply")
        assertTrue(await { viewModel.uiState.value.ttsFailure != null })
        val apiFailure = viewModel.uiState.value.ttsFailure
        assertNotNull(apiFailure)
        assertEquals(TtsFailureType.CONFIG, apiFailure!!.type)

        // Fix config with MockWebServer and Retry the same text.
        val mock = MockWebServer().apply { start() }
        server = mock
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        var played = false
        viewModel.runner.ttsEngine.trackPlayer = object : com.gotcha.audio.TtsAudioPlayer {
            override suspend fun play(
                audio: com.gotcha.audio.ParsedPcmAudio,
                request: com.gotcha.audio.ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): com.gotcha.audio.TtsResult {
                played = true
                return com.gotcha.audio.TtsResult.Success()
            }
            override fun stopCurrent() {}
        }
        saveAndRefresh {
            it.copy(ttsProvider = AudioProvider.API, ttsApiBaseUrl = mock.url("/v1").toString(), ttsApiModel = "kokoro")
        }
        viewModel.retrySpeaking()
        assertTrue(await { played && viewModel.uiState.value.ttsFailure == null && !viewModel.uiState.value.isSpeaking })
    }

    @Test
    fun `stopSpeaking cancels pending API synthesis cleanly without showing failure`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(
            MockResponse().setResponseCode(200).setBodyDelay(5, TimeUnit.SECONDS).setBody(okio.Buffer().write(wav))
        )
        var played = false
        viewModel.runner.ttsEngine.trackPlayer = object : com.gotcha.audio.TtsAudioPlayer {
            override suspend fun play(
                audio: com.gotcha.audio.ParsedPcmAudio,
                request: com.gotcha.audio.ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): com.gotcha.audio.TtsResult {
                played = true
                return com.gotcha.audio.TtsResult.Success()
            }
            override fun stopCurrent() {}
        }
        saveAndRefresh {
            it.copy(ttsProvider = AudioProvider.API, ttsApiBaseUrl = mock.url("/v1").toString(), ttsApiModel = "kokoro")
        }
        viewModel.speak("Long sentence")
        assertTrue(viewModel.uiState.value.isSpeaking)

        viewModel.stopSpeaking()
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(viewModel.uiState.value.isSpeaking)
        assertNull("stopping must not show an error banner", viewModel.uiState.value.ttsFailure)
        assertFalse("stopped request must not play late audio", played)
    }

    @Test
    fun `testVoice tests selected provider and reports real errors instead of false success`() = kotlinx.coroutines.runBlocking {
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE) }
        val disabled = viewModel.testVoice(Language.ENGLISH)
        assertEquals(TtsFailureType.DISABLED, (disabled as VoiceTestResult.Failure).failure.type)

        // API draft with missing model fails with CONFIG (never falls back silently to Android!).
        val badApi = viewModel.testVoice(
            Language.ENGLISH,
            settingsRepo.load().copy(
                ttsProvider = AudioProvider.API,
                ttsApiBaseUrl = "https://example.com/v1",
                ttsApiModel = ""
            )
        )
        assertEquals(TtsFailureType.CONFIG, (badApi as VoiceTestResult.Failure).failure.type)

        // Android init failure returns ENGINE_INIT rather than false success.
        val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        val shadowTts = shadowOf(tts)
        shadowTts.onInitListener.onInit(TextToSpeech.ERROR)
        val initFail = viewModel.testVoice(
            Language.ENGLISH,
            settingsRepo.load().copy(ttsProvider = AudioProvider.ANDROID)
        )
        assertEquals(TtsFailureType.ENGINE_INIT, (initFail as VoiceTestResult.Failure).failure.type)

        // Android VOICE_MISSING is preserved so Settings can still show the install dialog.
        shadowTts.onInitListener.onInit(TextToSpeech.SUCCESS)
        val missingVoice = viewModel.testVoice(
            Language.RUSSIAN,
            settingsRepo.load().copy(ttsProvider = AudioProvider.ANDROID)
        )
        assertEquals(TtsFailureType.VOICE_MISSING, (missingVoice as VoiceTestResult.Failure).failure.type)

        // API success returns VoiceTestResult.Success.
        val mock = MockWebServer().apply { start() }
        server = mock
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        viewModel.runner.ttsEngine.trackPlayer = object : com.gotcha.audio.TtsAudioPlayer {
            override suspend fun play(
                audio: com.gotcha.audio.ParsedPcmAudio,
                request: com.gotcha.audio.ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): com.gotcha.audio.TtsResult = com.gotcha.audio.TtsResult.Success()
            override fun stopCurrent() {}
        }
        val ok = viewModel.testVoice(
            Language.ENGLISH,
            settingsRepo.load().copy(
                ttsProvider = AudioProvider.API,
                ttsApiBaseUrl = mock.url("/v1").toString(),
                ttsApiModel = "kokoro"
            )
        )
        assertEquals(VoiceTestResult.Success(), ok)
    }

    @Test
    fun `TTS failure banner is scoped to originating session and retry preserves session ownership`() = runBlocking {
        val sessionA = ChatSession(id = "session-a", title = "Chat A", lastModified = 10L, messages = emptyList())
        val sessionB = ChatSession(id = "session-b", title = "Chat B", lastModified = 20L, messages = emptyList())
        viewModel.runner.historyRepository.saveSession(sessionA)
        viewModel.runner.historyRepository.saveSession(sessionB)

        viewModel.openSession("session-a")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-a" })

        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE) }
        viewModel.speak("Reply from A")

        val failureA = viewModel.uiState.value.ttsFailure
        assertNotNull(failureA)
        assertEquals("session-a", failureA!!.sessionId)
        assertEquals("Reply from A", failureA.text)

        // Switching to session B or a fresh chat hides session A's failure banner.
        viewModel.openSession("session-b")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-b" })
        assertNull("session A failure must not follow user into session B", viewModel.uiState.value.ttsFailure)

        viewModel.clearChat()
        assertNull("session A failure must not follow user into new chat", viewModel.uiState.value.ttsFailure)

        // Returning to session A restores its failure card and retry stays scoped to session A.
        viewModel.openSession("session-a")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-a" })
        val restored = viewModel.uiState.value.ttsFailure
        assertNotNull(restored)
        assertEquals("session-a", restored!!.sessionId)
        assertEquals("Reply from A", restored.text)

        viewModel.retrySpeaking()
        val retried = viewModel.uiState.value.ttsFailure
        assertNotNull(retried)
        assertEquals("session-a", retried!!.sessionId)
        assertEquals("Reply from A", retried.text)
        assertTrue(retried.attemptId > restored.attemptId)

        // Auto-read failure originating from session A while viewing session B stays hidden on B.
        viewModel.dismissTtsFailure()
        viewModel.openSession("session-b")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-b" })
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE, autoReadReplies = true) }
        viewModel.runner.speak("Background reply A", isAutoRead = true, sessionId = "session-a")
        assertNull("background session A failure must not show on session B", viewModel.uiState.value.ttsFailure)

        viewModel.openSession("session-a")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-a" })
        assertEquals("Background reply A", viewModel.uiState.value.ttsFailure?.text)
    }

    @Test
    fun `testVoice reports explicit fallback notice when selected Android voice is missing or wrong language`() =
        runBlocking {
            val englishVoice = Voice(
                "en-us-x-good",
                Language.ENGLISH.locale,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_NORMAL,
                false,
                emptySet()
            )
            val frenchVoice = Voice(
                "fr-fr-x-other",
                Language.FRENCH.locale,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_NORMAL,
                false,
                emptySet()
            )
            ShadowTextToSpeech.addVoice(englishVoice)
            ShadowTextToSpeech.addVoice(frenchVoice)
            val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
            val shadowTts = shadowOf(tts)
            shadowTts.onInitListener.onInit(TextToSpeech.SUCCESS)

            suspend fun completeNextUtterance() {
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline && viewModel.runner.ttsEngine.lastUtteranceId == null) {
                    delay(10)
                }
                val id = viewModel.runner.ttsEngine.lastUtteranceId!!
                val listener = shadowTts.utteranceProgressListener
                listener.onStart(id)
                listener.onDone(id)
            }

            // Missing voice name reports fallbackNotice mentioning the voice and "not found".
            run {
                val prevId = viewModel.runner.ttsEngine.lastUtteranceId
                val job = async {
                    viewModel.testVoice(
                        Language.ENGLISH,
                        settingsRepo.load().copy(
                            ttsProvider = AudioProvider.ANDROID,
                            androidTtsVoice = "missing-voice-xyz"
                        )
                    )
                }
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline && viewModel.runner.ttsEngine.lastUtteranceId == prevId) {
                    delay(10)
                }
                completeNextUtterance()
                val res = job.await() as VoiceTestResult.Success
                assertNotNull(res.fallbackNotice)
                assertTrue(res.fallbackNotice!!.contains("missing-voice-xyz"))
                assertTrue(res.fallbackNotice!!.contains("not found", ignoreCase = true))
            }

            // Wrong-language voice reports fallbackNotice mentioning the voice and language mismatch.
            run {
                val prevId = viewModel.runner.ttsEngine.lastUtteranceId
                val job = async {
                    viewModel.testVoice(
                        Language.ENGLISH,
                        settingsRepo.load().copy(
                            ttsProvider = AudioProvider.ANDROID,
                            androidTtsVoice = "fr-fr-x-other"
                        )
                    )
                }
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline && viewModel.runner.ttsEngine.lastUtteranceId == prevId) {
                    delay(10)
                }
                completeNextUtterance()
                val res = job.await() as VoiceTestResult.Success
                assertNotNull(res.fallbackNotice)
                assertTrue(res.fallbackNotice!!.contains("fr-fr-x-other"))
                assertTrue(res.fallbackNotice!!.contains("English", ignoreCase = true))
            }

            // Matching selected voice succeeds with no fallback notice.
            run {
                val prevId = viewModel.runner.ttsEngine.lastUtteranceId
                val job = async {
                    viewModel.testVoice(
                        Language.ENGLISH,
                        settingsRepo.load().copy(
                            ttsProvider = AudioProvider.ANDROID,
                            androidTtsVoice = "en-us-x-good"
                        )
                    )
                }
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline && viewModel.runner.ttsEngine.lastUtteranceId == prevId) {
                    delay(10)
                }
                completeNextUtterance()
                val res = job.await() as VoiceTestResult.Success
                assertNull(res.fallbackNotice)
            }
        }

    @Test
    fun `auto-read dedupe is scoped per session so a second chat still shows its own failure card`() = runBlocking {
        val sessionA = ChatSession(id = "session-a", title = "Chat A", lastModified = 10L, messages = emptyList())
        val sessionB = ChatSession(id = "session-b", title = "Chat B", lastModified = 20L, messages = emptyList())
        viewModel.runner.historyRepository.saveSession(sessionA)
        viewModel.runner.historyRepository.saveSession(sessionB)
        saveAndRefresh { it.copy(ttsProvider = AudioProvider.NONE, autoReadReplies = true) }

        // First auto-read failure in session A publishes session A's card.
        viewModel.openSession("session-a")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-a" })
        viewModel.runner.speak("Reply A1", isAutoRead = true, sessionId = "session-a")
        assertEquals("session-a", viewModel.uiState.value.ttsFailure?.sessionId)
        assertEquals("Reply A1", viewModel.uiState.value.ttsFailure?.text)

        // Repeated auto-read failure in session A with identical config is still deduped.
        viewModel.dismissTtsFailure()
        viewModel.runner.speak("Reply A2", isAutoRead = true, sessionId = "session-a")
        assertNull("duplicate auto-read failure in same session must dedupe", viewModel.uiState.value.ttsFailure)

        // Same config/error in session B must NOT be hidden by session A's dedupe key.
        viewModel.openSession("session-b")
        assertTrue(await { viewModel.uiState.value.activeSessionId == "session-b" })
        viewModel.runner.speak("Reply B1", isAutoRead = true, sessionId = "session-b")
        val failureB = viewModel.uiState.value.ttsFailure
        assertNotNull("session B must receive its own auto-read failure card", failureB)
        assertEquals("session-b", failureB!!.sessionId)
        assertEquals("Reply B1", failureB.text)

        // Repeat in session B still dedupes.
        viewModel.dismissTtsFailure()
        viewModel.runner.speak("Reply B2", isAutoRead = true, sessionId = "session-b")
        assertNull("duplicate auto-read failure in session B must dedupe", viewModel.uiState.value.ttsFailure)
    }

    @Test
    fun `testVoice preserves fallbackNotice even when an overlapping request clears shared lastVoiceFallbackNotice`() =
        runBlocking {
            val frenchVoice = Voice(
                "fr-fr-x-other",
                Language.FRENCH.locale,
                Voice.QUALITY_HIGH,
                Voice.LATENCY_NORMAL,
                false,
                emptySet()
            )
            ShadowTextToSpeech.addVoice(frenchVoice)
            val tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
            val shadowTts = shadowOf(tts)
            shadowTts.onInitListener.onInit(TextToSpeech.SUCCESS)

            val prevId = viewModel.runner.ttsEngine.lastUtteranceId
            val testJob = async {
                viewModel.testVoice(
                    Language.ENGLISH,
                    settingsRepo.load().copy(
                        ttsProvider = AudioProvider.ANDROID,
                        androidTtsVoice = "missing-voice-xyz"
                    )
                )
            }
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline && viewModel.runner.ttsEngine.lastUtteranceId == prevId) {
                delay(10)
            }
            val id = viewModel.runner.ttsEngine.lastUtteranceId!!
            shadowTts.utteranceProgressListener.onStart(id)
            shadowTts.utteranceProgressListener.onDone(id)

            // Wait briefly for the IO coroutine to write lastVoiceFallbackNotice, then
            // let a newer request clear the shared field before testJob resumes on Main.
            delay(20)
            viewModel.runner.ttsEngine.speakResult("Overlap", AudioProvider.NONE)
            assertNull(viewModel.runner.ttsEngine.lastVoiceFallbackNotice)

            val res = testJob.await() as VoiceTestResult.Success
            assertNotNull("fallback notice must come from per-request TtsResult.Success", res.fallbackNotice)
            assertTrue(res.fallbackNotice!!.contains("missing-voice-xyz"))
            assertTrue(res.fallbackNotice!!.contains("not found", ignoreCase = true))
        }
}
