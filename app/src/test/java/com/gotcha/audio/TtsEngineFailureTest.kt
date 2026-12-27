package com.gotcha.audio

import android.app.Application
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.Language
import com.gotcha.i18n.StringLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTextToSpeech
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsEngineFailureTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var ttsEngine: TtsEngine
    private lateinit var tts: TextToSpeech
    private lateinit var shadowTts: ShadowTextToSpeech
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        ShadowTextToSpeech.reset()
        ShadowTextToSpeech.addLanguageAvailability(Language.ENGLISH.locale)
        ttsEngine = TtsEngine(app)
        tts = ShadowTextToSpeech.getLastTextToSpeechInstance()
        shadowTts = shadowOf(tts)
    }

    @After
    fun tearDown() {
        ttsEngine.shutdown()
        ShadowTextToSpeech.reset()
        server?.shutdown()
    }

    private fun initAndroid(status: Int = TextToSpeech.SUCCESS) {
        shadowTts.onInitListener.onInit(status)
    }

    private fun captureListener(): UtteranceProgressListener = shadowTts.utteranceProgressListener

    private fun captureLastUtteranceId(): String = ttsEngine.lastUtteranceId!!

    private suspend fun awaitCondition(timeoutMs: Long = 3_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            delay(10)
        }
        return predicate()
    }

    @Test
    fun `disabled provider returns DISABLED failure`() = runBlocking {
        val result = ttsEngine.speakResult("Hello", AudioProvider.NONE)
        assertTrue(result is TtsResult.Failure)
        assertEquals(TtsFailureType.DISABLED, result.failureOrNull?.type)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `text that sanitizes to blank returns EMPTY_TEXT instead of false success`() = runBlocking {
        initAndroid()
        val result = ttsEngine.speakResult("```kotlin\nval x = 1\n``` 🎉", AudioProvider.ANDROID)
        assertEquals(TtsFailureType.EMPTY_TEXT, result.failureOrNull?.type)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `Android init failure returns ENGINE_INIT with status detail`() = runBlocking {
        initAndroid(TextToSpeech.ERROR)
        val result = ttsEngine.speakResult("Hello", AudioProvider.ANDROID)
        assertEquals(TtsFailureType.ENGINE_INIT, result.failureOrNull?.type)
        assertEquals(TextToSpeech.ERROR, result.failureOrNull?.ttsCode)
        assertNull(ttsEngine.lastLanguageUnavailable)
    }

    @Test
    fun `Android init timeout returns TIMEOUT without claiming missing voice`() = runBlocking {
        ttsEngine.primaryBindTimeoutMs = 80L
        val result = ttsEngine.speakResult("Hello", AudioProvider.ANDROID)
        assertEquals(TtsFailureType.TIMEOUT, result.failureOrNull?.type)
        assertNull(ttsEngine.lastLanguageUnavailable)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `Android onError errorCode preserves real failure classification`() = runBlocking {
        initAndroid()
        val deferred = async { ttsEngine.speakResult("Hello", AudioProvider.ANDROID) }
        assertTrue(awaitCondition { shadowTts.lastSpokenText == "Hello" && ttsEngine.lastUtteranceId != null })
        val listener = captureListener()
        val utteranceId = captureLastUtteranceId()
        // Stale callback for a different utterance ID must be ignored.
        listener.onError("stale_id", TextToSpeech.ERROR_NETWORK)
        assertFalse(deferred.isCompleted)

        listener.onError(utteranceId, TextToSpeech.ERROR_OUTPUT)
        val result = deferred.await()
        assertEquals(TtsFailureType.PLAYBACK, result.failureOrNull?.type)
        assertEquals(TextToSpeech.ERROR_OUTPUT, result.failureOrNull?.ttsCode)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `Android missing utterance callbacks time out cleanly`() = runBlocking {
        initAndroid()
        ttsEngine.utteranceStartTimeoutMs = 80L
        val result = ttsEngine.speakResult("Hello", AudioProvider.ANDROID)
        assertEquals(TtsFailureType.TIMEOUT, result.failureOrNull?.type)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `Android stop cancels quietly as Cancelled while unexpected onStop reports PLAYBACK`() = runBlocking {
        initAndroid()
        val cancelledSpeak = async { ttsEngine.speakResult("Hello", AudioProvider.ANDROID) }
        assertTrue(awaitCondition { shadowTts.lastSpokenText == "Hello" && ttsEngine.lastUtteranceId != null })
        ttsEngine.stop()
        assertEquals(TtsResult.Cancelled, cancelledSpeak.await())
        assertFalse(ttsEngine.isSpeaking.value)

        val interruptedSpeak = async { ttsEngine.speakResult("World", AudioProvider.ANDROID) }
        assertTrue(awaitCondition { shadowTts.lastSpokenText == "World" && ttsEngine.lastUtteranceId != null })
        captureListener().onStop(captureLastUtteranceId(), true)
        val result = interruptedSpeak.await()
        assertEquals(TtsFailureType.PLAYBACK, result.failureOrNull?.type)
    }

    @Test
    fun `API config errors distinguish Samosa sign-in, missing URL, invalid URL, and missing model`() = runBlocking {
        ttsEngine.configureApi("", "", AudioProvider.SAMOSA_AI)
        val samosa = ttsEngine.speakResult("Hi", AudioProvider.SAMOSA_AI, apiModel = "kokoro")
        assertEquals(TtsFailureType.CONFIG, samosa.failureOrNull?.type)
        assertTrue(samosa.failureOrNull!!.message.contains("Samosa AI"))

        ttsEngine.configureApi("", "", AudioProvider.API)
        val missingUrl = ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro")
        assertEquals(TtsFailureType.CONFIG, missingUrl.failureOrNull?.type)
        assertTrue(missingUrl.failureOrNull!!.message.contains("base URL"))

        ttsEngine.configureApi("not-a-url", "k", AudioProvider.API)
        val invalidUrl = ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro")
        assertEquals(TtsFailureType.CONFIG, invalidUrl.failureOrNull?.type)
        assertTrue(invalidUrl.failureOrNull!!.message.contains("valid"))

        ttsEngine.configureApi("https://example.com/v1", "k", AudioProvider.API)
        val missingModel = ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "")
        assertEquals(TtsFailureType.CONFIG, missingModel.failureOrNull?.type)
        assertTrue(missingModel.failureOrNull!!.message.contains("model"))
    }

    @Test
    fun `API HTTP errors, empty audio, and malformed audio return structured failures`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        server = mock
        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)

        mock.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        assertEquals(
            TtsFailureType.AUTH,
            ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro").failureOrNull?.type
        )

        mock.enqueue(MockResponse().setResponseCode(429))
        assertEquals(
            TtsFailureType.RATE_LIMITED,
            ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro").failureOrNull?.type
        )

        mock.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        assertEquals(
            TtsFailureType.SERVER,
            ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro").failureOrNull?.type
        )

        mock.enqueue(MockResponse().setResponseCode(200).setBody(""))
        assertEquals(
            TtsFailureType.INVALID_AUDIO,
            ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro").failureOrNull?.type
        )

        mock.enqueue(MockResponse().setResponseCode(200).setBody("""{"error":"not audio"}"""))
        assertEquals(
            TtsFailureType.INVALID_AUDIO,
            ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro").failureOrNull?.type
        )
    }

    @Test
    fun `API playback failures propagate from trackPlayer and success resets speaking`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        server = mock
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)

        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: StringLookup,
                timeoutSlackMs: Long
            ): TtsResult = TtsResult.Failure(TtsFailures.of(TtsFailureType.TIMEOUT, strings, detail = "marker timeout"))

            override fun stopCurrent() {}
        }
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        val timeout = ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro")
        assertEquals(TtsFailureType.TIMEOUT, timeout.failureOrNull?.type)
        assertFalse(ttsEngine.isSpeaking.value)

        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: StringLookup,
                timeoutSlackMs: Long
            ): TtsResult = TtsResult.Success

            override fun stopCurrent() {}
        }
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        assertEquals(TtsResult.Success, ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro"))
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `API network failure returns NETWORK failure`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        val deadUrl = mock.url("/v1").toString()
        mock.shutdown()
        ttsEngine.configureApi(deadUrl, "key", AudioProvider.API)
        val result = ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro")
        assertEquals(TtsFailureType.NETWORK, result.failureOrNull?.type)
    }

    @Test
    fun `overlapping API speaks let newer request own isSpeaking and stop cancels without late audio`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        server = mock
        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)

        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        val calls = java.util.concurrent.atomic.AtomicInteger(0)

        ttsEngine.trackPlayer = object : TtsAudioPlayer {
            override suspend fun play(
                audio: ParsedPcmAudio,
                request: ActiveTtsRequest,
                strings: StringLookup,
                timeoutSlackMs: Long
            ): TtsResult {
                return if (calls.incrementAndGet() == 1) {
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                    TtsResult.Success
                } else {
                    secondEntered.complete(Unit)
                    releaseSecond.await()
                    TtsResult.Success
                }
            }

            override fun stopCurrent() {}
        }

        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))

        val first = async { ttsEngine.speakResult("First", AudioProvider.API, apiModel = "kokoro") }
        firstEntered.await()
        val second = async { ttsEngine.speakResult("Second", AudioProvider.API, apiModel = "kokoro") }
        delay(50)
        releaseFirst.complete(Unit)
        assertEquals(TtsResult.Cancelled, first.await())

        secondEntered.await()
        assertTrue("newer request must keep isSpeaking true after stale completion", ttsEngine.isSpeaking.value)
        releaseSecond.complete(Unit)
        assertEquals(TtsResult.Success, second.await())
        assertFalse(ttsEngine.isSpeaking.value)

        // Stop during HTTP synthesis cancels cleanly without starting playback.
        val slowPlayCount = calls.get()
        mock.enqueue(MockResponse().setResponseCode(200).setBodyDelay(5, TimeUnit.SECONDS).setBody(okio.Buffer().write(wav)))
        val stopped = async { ttsEngine.speakResult("Third", AudioProvider.API, apiModel = "kokoro") }
        delay(80)
        ttsEngine.stop()
        assertEquals(TtsResult.Cancelled, stopped.await())
        assertEquals("stopped request must never start playback", slowPlayCount, calls.get())
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `refreshApiModelsResult surfaces HTTP error instead of empty list`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        server = mock
        ttsEngine.configureApi("", "", AudioProvider.API)
        assertTrue(ttsEngine.refreshApiModelsResult().exceptionOrNull() is TtsFailureException)

        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)
        mock.enqueue(MockResponse().setResponseCode(502).setBody("bad gateway"))
        val err = ttsEngine.refreshApiModelsResult().exceptionOrNull()
        assertTrue(err is AudioHttpException)
        assertEquals(502, (err as AudioHttpException).code)
    }
}
