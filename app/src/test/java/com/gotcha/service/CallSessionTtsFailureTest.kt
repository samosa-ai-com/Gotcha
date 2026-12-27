package com.gotcha.service

import android.app.Application
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.gotcha.agent.MessageKind
import com.gotcha.agent.PendingQuestion
import com.gotcha.audio.ActiveTtsRequest
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.ParsedPcmAudio
import com.gotcha.audio.SttEngine
import com.gotcha.audio.TtsAudioPlayer
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.TtsFailureTest
import com.gotcha.audio.TtsFailureType
import com.gotcha.audio.TtsFailures
import com.gotcha.audio.TtsResult
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.stringLookup
import com.gotcha.testsupport.FakeAndroidKeyStore
import io.mockk.coEvery
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import java.lang.reflect.Method
import java.time.Duration

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallSessionTtsFailureTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var sttEngine: SttEngine
    private lateinit var ttsEngine: TtsEngine
    private lateinit var controller: CallSessionController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        FakeAndroidKeyStore.setUp()
        shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        settingsRepo = SettingsRepository(app)
        sttEngine = spyk(SttEngine(app))
        ttsEngine = spyk(TtsEngine(app))
        controller = CallSessionController(app, scope, settingsRepo, sttEngine, ttsEngine)
    }

    @After
    fun tearDown() {
        controller.endCall()
        ttsEngine.shutdown()
        server?.shutdown()
    }

    private fun validApiSettings(ttsUrl: String = "https://example.com/v1") = Settings(
        provider = LlmProvider.OPENAI_COMPATIBLE,
        baseUrl = "https://api.openai.com/v1",
        apiKey = "llm-key",
        sttProvider = AudioProvider.API,
        sttApiBaseUrl = "https://api.openai.com/v1",
        sttApiModel = "whisper-1",
        ttsProvider = AudioProvider.API,
        ttsApiBaseUrl = ttsUrl,
        ttsApiModel = "kokoro",
        ttsVoice = "af_heart"
    )

    private fun await(timeoutMs: Long = 5_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            if (predicate()) return true
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return predicate()
    }

    private fun invokeFinishTurn(text: String) {
        val tokenField = CallSessionController::class.java.getDeclaredField("callToken").apply { isAccessible = true }
        val genField = CallSessionController::class.java.getDeclaredField(
            "turnGeneration"
        ).apply { isAccessible = true }
        val token = tokenField.getLong(controller)
        val gen = genField.getLong(controller)
        val m: Method = CallSessionController::class.java.getDeclaredMethod(
            "finishTurn",
            String::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
            kotlin.coroutines.Continuation::class.java
        )
        m.isAccessible = true
        runBlocking {
            kotlinx.coroutines.suspendCancellableCoroutine<Unit> { cont ->
                m.invoke(controller, text, token, gen, cont)
            }
        }
    }

    @Test
    fun `greeting TTS failure reports specific cause and still transitions STARTING to READY`() {
        settingsRepo.save(validApiSettings().copy(ttsProvider = AudioProvider.ANDROID))
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()).onInitListener.onInit(TextToSpeech.ERROR)

        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })
        assertTrue("expected specific init error, got $errors", errors.any { it.contains("engine", ignoreCase = true) })
    }

    @Test
    fun `mid-call disabled TTS surfaces DISABLED message instead of silently succeeding`() {
        settingsRepo.save(validApiSettings())
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Success()
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })

        settingsRepo.save(validApiSettings().copy(ttsProvider = AudioProvider.NONE))
        val narrate = CallSessionController::class.java.getDeclaredMethod(
            "narrate",
            String::class.java,
            com.gotcha.i18n.Language::class.java
        )
        narrate.isAccessible = true
        val stateField = CallSessionController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<CallState>).value = CallState.THINKING

        narrate.invoke(controller, "Checking screen", com.gotcha.i18n.Language.ENGLISH)
        assertTrue("expected disabled TTS message, got $errors", errors.any { it.contains("turned off") })
    }

    @Test
    fun `reply TTS failure on hands-free auto-end call preserves unread reply and failure card instead of closing`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        // 1. LLM response for the turn.
        mock.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"choices":[{"message":{"role":"assistant","content":"Your package arrives at 5pm."}}]}"""
            )
        )
        settingsRepo.save(
            validApiSettings(ttsUrl = mock.url("/v1").toString()).copy(
                baseUrl = mock.url("/v1").toString(),
                model = "gpt-4o-mini"
            )
        )
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }

        var greetingSent = false
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            if (!greetingSent) {
                greetingSent = true
                TtsResult.Success()
            } else {
                TtsResult.Failure(
                    TtsFailures.of(TtsFailureType.SERVER, app.stringLookup())
                )
            }
        }

        // Prevent hands-free loop from touching real AudioRecord in this unit test.
        coEvery { sttEngine.listenForUtterance(any(), any(), any(), any(), any(), any()) } coAnswers {
            kotlinx.coroutines.delay(10_000)
            com.gotcha.audio.ListenResult()
        }

        assertTrue(controller.startWakeWordCall())
        assertTrue(await { controller.state.value == CallState.LISTENING || controller.state.value == CallState.READY })

        // Invoke finishTurn via the controller's own scope.
        val done = CompletableDeferred<Throwable?>()
        scope.run {
            val job = async {
                invokeFinishTurn("When does my package arrive?")
            }
            job.invokeOnCompletion { done.complete(it) }
        }
        assertTrue(await { done.isCompleted })
        assertNull("finishTurn failed: ${done.getCompleted()}", done.getCompleted())

        // Must stay active (not auto-ended), preserve unread reply + error card, and stop hands-free loop.
        assertTrue("hands-free auto-end must not hide failed reply", controller.isActive())
        assertEquals(CallState.READY, controller.state.value)
        assertFalse(controller.isHandsFree)
        val failure = controller.ttsFailure.value
        assertNotNull(failure)
        assertEquals("Your package arrives at 5pm.", failure!!.text)
        assertTrue(
            errors.any { it.contains("Your package arrives at 5pm.") && it.contains("server", ignoreCase = true) }
        )
        assertTrue(
            controller.transcript.value.any {
                it.kind == MessageKind.ERROR && it.text.contains("Your package arrives at 5pm.")
            }
        )

        // Retry replays the exact reply and clears the card on success.
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Success()
        controller.retryTts()
        assertTrue(await { controller.ttsFailure.value == null && controller.state.value == CallState.READY })
    }

    @Test
    fun `question remains displayed and answerable when TTS fails`() {
        settingsRepo.save(validApiSettings())
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Failure(
            TtsFailures.of(TtsFailureType.NETWORK, app.stringLookup())
        )
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })

        val answerDeferred = scope.async {
            controller.awaitQuestionAnswer(PendingQuestion("Which calendar?", listOf("Work", "Personal")))
        }
        assertTrue(
            await {
                controller.transcript.value.any { it.text.contains("Which calendar?") } &&
                    controller.state.value == CallState.WAITING_USER
            }
        )
        // Complete the question gate directly as stopMic/finishTurn does.
        val gateField = CallSessionController::class.java.getDeclaredField("questionGate").apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val gate = gateField.get(controller) as CompletableDeferred<String>?
        assertNotNull(gate)
        gate!!.complete("Work")
        assertTrue(await { answerDeferred.isCompleted })
        assertEquals("Work", answerDeferred.getCompleted())
        assertTrue(errors.any { it.contains("Couldn't reach", ignoreCase = true) })
    }

    @Test
    fun `confirmation remains answerable when TTS fails and stopAgent suppresses cancellation error`() {
        settingsRepo.save(validApiSettings())
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Success()
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })

        // Fail confirmation TTS.
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Failure(
            TtsFailures.of(TtsFailureType.RATE_LIMITED, app.stringLookup())
        )
        val confirmDeferred = scope.async {
            controller.awaitConfirmation(listOf("delete_file"), "Delete temp file")
        }
        assertTrue(await { controller.state.value == CallState.WAITING_USER })
        assertTrue(await { errors.any { it.contains("429") } })
        assertTrue(controller.transcript.value.any { it.text.contains("Delete temp file") })

        // Cancel cleanly without adding cancellation error.
        val errorCountBeforeCancel = errors.size
        confirmDeferred.cancel()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(errorCountBeforeCancel, errors.size)
        assertTrue(controller.isActive())

        // Also ensure cancelled reply speech produces no error.
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Cancelled
        controller.stopAgent()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(CallState.READY, controller.state.value)
        assertEquals(errorCountBeforeCancel, errors.size)
    }

    @Test
    fun `stopAgent during greeting API model discovery prevents late greeting speech and leaves call READY`() {
        settingsRepo.save(validApiSettings().copy(ttsVoice = ""))
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        var speakCalls = 0
        coEvery { ttsEngine.refreshApiModelsResult() } coAnswers {
            discoveryStarted.complete(Unit)
            releaseDiscovery.await()
            Result.success(emptyList())
        }
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            speakCalls++
            TtsResult.Success()
        }

        assertTrue(controller.startCall())
        assertTrue(await { discoveryStarted.isCompleted })
        controller.stopAgent()
        releaseDiscovery.complete(Unit)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

        assertEquals("late greeting must not speak after stopAgent", 0, speakCalls)
        assertEquals(CallState.READY, controller.state.value)
    }

    @Test
    fun `endCall during greeting API model discovery prevents late greeting speech and ends call cleanly`() {
        settingsRepo.save(validApiSettings().copy(ttsVoice = ""))
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        var speakCalls = 0
        coEvery { ttsEngine.refreshApiModelsResult() } coAnswers {
            discoveryStarted.complete(Unit)
            releaseDiscovery.await()
            Result.success(emptyList())
        }
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } coAnswers {
            speakCalls++
            TtsResult.Success()
        }

        assertTrue(controller.startCall())
        assertTrue(await { discoveryStarted.isCompleted })
        controller.endCall()
        releaseDiscovery.complete(Unit)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))

        assertEquals("late greeting must not speak after endCall", 0, speakCalls)
        assertFalse(controller.isActive())
        assertEquals(CallState.IDLE, controller.state.value)
    }

    @Test
    fun `panel speech survives call greeting timeout during API model discovery`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        settingsRepo.save(validApiSettings(ttsUrl = mock.url("/v1").toString()).copy(ttsVoice = ""))
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        controller.shortSpeechTimeoutMs = 150L
        controller.replySpeechTimeoutBaseMs = 150L

        coEvery { ttsEngine.refreshApiModelsResult() } coAnswers {
            discoveryStarted.complete(Unit)
            releaseDiscovery.await()
            Result.success(emptyList())
        }

        // Start call; greeting suspends in model discovery before claiming ttsEngine.
        assertTrue(controller.startCall())
        assertTrue(await { discoveryStarted.isCompleted })

        // Panel starts speaking on the shared real ttsEngine while call is waiting on discovery.
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        val panelStarted = CompletableDeferred<Unit>()
        val releasePanel = CompletableDeferred<Unit>()
        var panelCancelled = false
        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): TtsResult {
                panelStarted.complete(Unit)
                return try {
                    releasePanel.await()
                    if (request.cancelled) {
                        panelCancelled = true
                        TtsResult.Cancelled
                    } else {
                        TtsResult.Success()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    panelCancelled = true
                    throw e
                }
            }

            override fun stopCurrent() {}
        }
        val panelJob = scope.async {
            ttsEngine.speakResult("Panel read aloud", AudioProvider.API, apiModel = "kokoro", voice = "af_heart")
        }
        assertTrue(await { panelStarted.isCompleted })

        // Wait for call greeting discovery timeout to fire.
        val timeoutMsg = app.getString(com.gotcha.R.string.tts_error_callback_timeout)
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })
        assertTrue("expected timeout error from call greeting, got $errors", errors.any { it.contains(timeoutMsg) })
        assertFalse("call timeout must not cancel active panel speech", panelJob.isCompleted)
        assertTrue("panel should still be marked speaking", ttsEngine.isSpeaking.value)

        // Release both panel playback and blocked discovery; panel must complete cleanly as Success.
        releasePanel.complete(Unit)
        releaseDiscovery.complete(Unit)
        assertTrue(await { panelJob.isCompleted })
        assertFalse(panelCancelled)
        assertEquals(TtsResult.Success(), panelJob.getCompleted())
    }

    @Test
    fun `panel speech survives call narration timeout during API model discovery`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        settingsRepo.save(validApiSettings(ttsUrl = mock.url("/v1").toString()).copy(ttsVoice = "af_heart"))
        val errors = mutableListOf<String>()
        controller.onError = { errors += it }
        controller.shortSpeechTimeoutMs = 150L
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Success()
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })

        // Switch to blank voice so narration suspends in model discovery before claiming ttsEngine.
        settingsRepo.save(validApiSettings(ttsUrl = mock.url("/v1").toString()).copy(ttsVoice = ""))
        // Restore real speakResult for panel speech while stalling model discovery for narration.
        io.mockk.clearMocks(ttsEngine, answers = true)
        val discoveryStarted = CompletableDeferred<Unit>()
        val releaseDiscovery = CompletableDeferred<Unit>()
        coEvery { ttsEngine.refreshApiModelsResult() } coAnswers {
            discoveryStarted.complete(Unit)
            releaseDiscovery.await()
            Result.success(emptyList())
        }

        val stateField = CallSessionController::class.java.getDeclaredField("_state").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<CallState>).value = CallState.THINKING

        val narrate = CallSessionController::class.java.getDeclaredMethod(
            "narrate",
            String::class.java,
            com.gotcha.i18n.Language::class.java
        ).apply { isAccessible = true }
        narrate.invoke(controller, "Checking screen", com.gotcha.i18n.Language.ENGLISH)
        assertTrue(await { discoveryStarted.isCompleted })

        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        val panelStarted = CompletableDeferred<Unit>()
        val releasePanel = CompletableDeferred<Unit>()
        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): TtsResult {
                panelStarted.complete(Unit)
                releasePanel.await()
                return if (request.cancelled) TtsResult.Cancelled else TtsResult.Success()
            }

            override fun stopCurrent() {}
        }
        val panelJob = scope.async {
            ttsEngine.speakResult("Panel read aloud", AudioProvider.API, apiModel = "kokoro", voice = "af_heart")
        }
        assertTrue(await { panelStarted.isCompleted })

        // Let narration time out while panel is speaking.
        val timeoutMsg = app.getString(com.gotcha.R.string.tts_error_callback_timeout)
        assertTrue(await { errors.any { it.contains(timeoutMsg) } })
        assertFalse("narration timeout must not cancel active panel speech", panelJob.isCompleted)
        releasePanel.complete(Unit)
        releaseDiscovery.complete(Unit)
        assertTrue(await { panelJob.isCompleted })
        assertEquals(TtsResult.Success(), panelJob.getCompleted())
    }

    @Test
    fun `panel speech survives confirmation overlay close and timeout`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        settingsRepo.save(validApiSettings(ttsUrl = mock.url("/v1").toString()).copy(ttsVoice = "af_heart"))
        coEvery { ttsEngine.speakResult(any(), any(), any(), any(), any(), any(), any()) } returns TtsResult.Success()
        assertTrue(controller.startCall())
        assertTrue(await { controller.state.value == CallState.READY || controller.state.value == CallState.LISTENING })

        val confirmJob = scope.async {
            controller.awaitConfirmation(listOf("delete_file"), "Delete temp file")
        }
        assertTrue(await { controller.state.value == CallState.WAITING_USER })

        // Prompt finished; panel now starts reading aloud on the shared real ttsEngine.
        io.mockk.clearMocks(ttsEngine, answers = true)
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        val panelStarted = CompletableDeferred<Unit>()
        val releasePanel = CompletableDeferred<Unit>()
        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: com.gotcha.i18n.StringLookup,
                timeoutSlackMs: Long
            ): TtsResult {
                panelStarted.complete(Unit)
                releasePanel.await()
                return if (request.cancelled) TtsResult.Cancelled else TtsResult.Success()
            }

            override fun stopCurrent() {}
        }
        val panelJob = scope.async {
            ttsEngine.speakResult("Panel read aloud", AudioProvider.API, apiModel = "kokoro", voice = "af_heart")
        }
        assertTrue(await { panelStarted.isCompleted })

        // Closing/timing out the confirmation overlay runs askOverScreen's finally block.
        confirmJob.cancel()
        assertTrue(await { confirmJob.isCompleted && controller.state.value == CallState.THINKING })
        assertFalse("confirmation close/timeout must not cancel active panel speech", panelJob.isCompleted)
        assertTrue("panel should remain speaking", ttsEngine.isSpeaking.value)

        releasePanel.complete(Unit)
        assertTrue(await { panelJob.isCompleted })
        assertEquals(TtsResult.Success(), panelJob.getCompleted())
    }
}
