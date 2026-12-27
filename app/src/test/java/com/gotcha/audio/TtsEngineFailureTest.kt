package com.gotcha.audio

import android.app.Application
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.Language
import com.gotcha.i18n.StringLookup
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
            ): TtsResult = TtsResult.Success()

            override fun stopCurrent() {}
        }
        mock.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(wav)))
        assertEquals(TtsResult.Success(), ttsEngine.speakResult("Hi", AudioProvider.API, apiModel = "kokoro"))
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
                    TtsResult.Success()
                } else {
                    secondEntered.complete(Unit)
                    releaseSecond.await()
                    TtsResult.Success()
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
        assertEquals(TtsResult.Success(), second.await())
        assertFalse(ttsEngine.isSpeaking.value)

        // Stop during HTTP synthesis cancels cleanly without starting playback.
        val slowPlayCount = calls.get()
        mock.enqueue(
            MockResponse().setResponseCode(200).setBodyDelay(5, TimeUnit.SECONDS).setBody(okio.Buffer().write(wav))
        )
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

    // ---- BLOCKER: MODE_STATIC AudioTrack initial state & post-write readiness ----

    private class FakeStaticAudioTrack(
        initialState: Int,
        private val writeResult: Int? = null,
        private val postWriteState: Int = AudioTrack.STATE_INITIALIZED,
        private val markerStatus: Int = AudioTrack.SUCCESS,
        private val releaseThrows: Boolean = false
    ) : StaticAudioTrackHandle {
        override var state: Int = initialState
        var listener: AudioTrack.OnPlaybackPositionUpdateListener? = null
        var writeCalls = 0
        var playCalls = 0
        var pauseCalls = 0
        var flushCalls = 0
        var releaseCalls = 0
        var markerFrames = -1

        override fun setNotificationMarkerPosition(markerInFrames: Int): Int {
            markerFrames = markerInFrames
            return markerStatus
        }

        override fun setPlaybackPositionUpdateListener(listener: AudioTrack.OnPlaybackPositionUpdateListener?) {
            this.listener = listener
        }

        override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
            writeCalls++
            val res = writeResult ?: sizeInBytes
            if (res == sizeInBytes) state = postWriteState
            return res
        }

        override fun play() {
            playCalls++
        }

        override fun pause() {
            pauseCalls++
        }

        override fun flush() {
            flushCalls++
        }

        override fun release() {
            releaseCalls++
            if (releaseThrows) error("release boom")
        }
    }

    private fun testPcmAudio(bytes: Int = 4800): ParsedPcmAudio =
        (TtsAudioParser.parseWav(TtsFailureTest.buildWav(ByteArray(bytes))) as AudioParseResult.Valid).audio

    @Test
    fun `AndroidTtsAudioPlayer accepts MODE_STATIC initial STATE_NO_STATIC_DATA and plays after write`() = runBlocking {
        assertTrue(isStaticTrackInitialState(AudioTrack.STATE_NO_STATIC_DATA))
        assertTrue(isStaticTrackInitialState(AudioTrack.STATE_INITIALIZED))
        assertFalse(isStaticTrackInitialState(AudioTrack.STATE_UNINITIALIZED))

        val player = AndroidTtsAudioPlayer(app)
        player.minBufferSizeProvider = { _, _, _ -> 1024 }
        val track = FakeStaticAudioTrack(initialState = AudioTrack.STATE_NO_STATIC_DATA)
        player.staticTrackFactory = { _, _, _ -> track }
        val request = ActiveTtsRequest(1L)
        val audio = testPcmAudio(4800)

        val playback = async { player.play(audio, request, app.stringLookup(), timeoutSlackMs = 1_500L) }
        assertTrue(awaitCondition { track.playCalls == 1 && track.listener != null })
        assertEquals(1, track.writeCalls)
        assertEquals(AudioTrack.STATE_INITIALIZED, track.state)
        assertEquals(audio.frameCount, track.markerFrames)

        track.listener!!.onMarkerReached(null)
        assertEquals(TtsResult.Success(), playback.await())
        assertEquals(1, track.releaseCalls)
    }

    @Test
    fun `AndroidTtsAudioPlayer rejects unready track, short or negative write, marker timeout, and release failure`() =
        runBlocking {
            val audio = testPcmAudio(4800)
            val strings = app.stringLookup()

            // Initial STATE_UNINITIALIZED fails without writing or playing.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(initialState = AudioTrack.STATE_UNINITIALIZED)
                player.staticTrackFactory = { _, _, _ -> track }
                val res = player.play(audio, ActiveTtsRequest(10L), strings, 200L)
                assertEquals(TtsFailureType.PLAYBACK, res.failureOrNull?.type)
                assertEquals(0, track.writeCalls)
                assertEquals(0, track.playCalls)
                assertEquals(1, track.releaseCalls)
            }

            // Staying in STATE_NO_STATIC_DATA after write fails without playing.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(
                    initialState = AudioTrack.STATE_NO_STATIC_DATA,
                    postWriteState = AudioTrack.STATE_NO_STATIC_DATA
                )
                player.staticTrackFactory = { _, _, _ -> track }
                val res = player.play(audio, ActiveTtsRequest(11L), strings, 200L)
                assertEquals(TtsFailureType.PLAYBACK, res.failureOrNull?.type)
                assertEquals(1, track.writeCalls)
                assertEquals(0, track.playCalls)
                assertEquals(1, track.releaseCalls)
            }

            // Short write fails without playing.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(
                    initialState = AudioTrack.STATE_NO_STATIC_DATA,
                    writeResult = 100
                )
                player.staticTrackFactory = { _, _, _ -> track }
                val res = player.play(audio, ActiveTtsRequest(12L), strings, 200L)
                assertEquals(TtsFailureType.PLAYBACK, res.failureOrNull?.type)
                assertEquals(0, track.playCalls)
            }

            // Negative write fails without playing.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(
                    initialState = AudioTrack.STATE_NO_STATIC_DATA,
                    writeResult = AudioTrack.ERROR_BAD_VALUE
                )
                player.staticTrackFactory = { _, _, _ -> track }
                val res = player.play(audio, ActiveTtsRequest(13L), strings, 200L)
                assertEquals(TtsFailureType.PLAYBACK, res.failureOrNull?.type)
                assertEquals(0, track.playCalls)
            }

            // Missing marker callback returns TIMEOUT.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(initialState = AudioTrack.STATE_NO_STATIC_DATA)
                player.staticTrackFactory = { _, _, _ -> track }
                val res = player.play(testPcmAudio(240), ActiveTtsRequest(14L), strings, 50L)
                assertEquals(TtsFailureType.TIMEOUT, res.failureOrNull?.type)
                assertEquals(1, track.releaseCalls)
            }

            // Release failure after completed playback surfaces PLAYBACK failure.
            run {
                val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
                val track = FakeStaticAudioTrack(
                    initialState = AudioTrack.STATE_NO_STATIC_DATA,
                    releaseThrows = true
                )
                player.staticTrackFactory = { _, _, _ -> track }
                val job = async { player.play(audio, ActiveTtsRequest(15L), strings, 1_500L) }
                assertTrue(awaitCondition { track.listener != null })
                track.listener!!.onMarkerReached(null)
                assertEquals(TtsFailureType.PLAYBACK, job.await().failureOrNull?.type)
            }
        }

    @Test
    fun `stale request cancel hook never pauses or flushes newer AudioTrack`() = runBlocking {
        val player = AndroidTtsAudioPlayer(app).apply { minBufferSizeProvider = { _, _, _ -> 1024 } }
        val track1 = FakeStaticAudioTrack(initialState = AudioTrack.STATE_NO_STATIC_DATA)
        val track2 = FakeStaticAudioTrack(initialState = AudioTrack.STATE_NO_STATIC_DATA)
        val tracks = ArrayDeque(listOf(track1, track2))
        player.staticTrackFactory = { _, _, _ -> tracks.removeFirst() }

        val req1 = ActiveTtsRequest(100L)
        val req2 = ActiveTtsRequest(101L)
        val audio = testPcmAudio(4800)

        val play1 = async { player.play(audio, req1, app.stringLookup(), 1_500L) }
        assertTrue(awaitCondition { track1.playCalls == 1 })
        req1.cancel()
        assertEquals(TtsResult.Cancelled, play1.await())
        assertEquals(1, track1.pauseCalls)
        assertEquals(1, track1.flushCalls)

        val play2 = async { player.play(audio, req2, app.stringLookup(), 1_500L) }
        assertTrue(awaitCondition { track2.playCalls == 1 })
        // Repeating cancel on req1 must not touch track2.
        req1.cancel()
        assertEquals(0, track2.pauseCalls)
        assertEquals(0, track2.flushCalls)

        track2.listener!!.onMarkerReached(null)
        assertEquals(TtsResult.Success(), play2.await())
    }

    // ---- MAJOR 1: Overall OkHttp callTimeout maps to TIMEOUT, not Cancelled ----

    @Test
    fun `TtsEngine maps overall callTimeout to TIMEOUT failure while explicit stop returns Cancelled`() = runBlocking {
        val mock = MockWebServer().apply { start() }
        server = mock
        ttsEngine.speechCallTimeoutSeconds = 1L
        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)

        val wav = TtsFailureTest.buildWav(ByteArray(4800))
        mock.enqueue(
            MockResponse().setResponseCode(200).setBodyDelay(3, TimeUnit.SECONDS).setBody(okio.Buffer().write(wav))
        )
        val timeoutResult = ttsEngine.speakResult("Slow speech", AudioProvider.API, apiModel = "kokoro")
        assertEquals(TtsFailureType.TIMEOUT, timeoutResult.failureOrNull?.type)
        assertFalse(ttsEngine.isSpeaking.value)

        // Explicit stop during slow speech still returns quiet Cancelled.
        ttsEngine.speechCallTimeoutSeconds = 10L
        ttsEngine.configureApi(mock.url("/v1").toString(), "key", AudioProvider.API)
        mock.enqueue(
            MockResponse().setResponseCode(200).setBodyDelay(5, TimeUnit.SECONDS).setBody(okio.Buffer().write(wav))
        )
        val cancelledDeferred = async { ttsEngine.speakResult("Cancel me", AudioProvider.API, apiModel = "kokoro") }
        delay(80)
        ttsEngine.stop()
        assertEquals(TtsResult.Cancelled, cancelledDeferred.await())
        assertFalse(ttsEngine.isSpeaking.value)
    }

    // ---- MAJOR 3: Android stop/start interleaving & stale stop isolation ----

    @Test
    fun `stop winning before Android init finishes prevents tts speak from ever being queued`() = runBlocking {
        val speakJob = async { ttsEngine.speakResult("Must not speak", AudioProvider.ANDROID) }
        delay(40)
        ttsEngine.stop()
        // Now release init — the cancelled request must never queue tts.speak().
        initAndroid()
        assertEquals(TtsResult.Cancelled, speakJob.await())
        assertNull(shadowTts.lastSpokenText)
        assertFalse(ttsEngine.isSpeaking.value)
    }

    @Test
    fun `superseded Android request cleanup and timeout never stop newer utterance or clear isSpeaking`() = runBlocking {
        initAndroid()
        ttsEngine.utteranceStartTimeoutMs = 120L

        val first = async { ttsEngine.speakResult("First utterance", AudioProvider.ANDROID) }
        assertTrue(
            awaitCondition { shadowTts.lastSpokenText == "First utterance" && ttsEngine.lastUtteranceId != null }
        )
        val firstId = captureLastUtteranceId()

        // Launch a second utterance while the first is still pending.
        val second = async { ttsEngine.speakResult("Second utterance", AudioProvider.ANDROID) }
        assertEquals(TtsResult.Cancelled, first.await())
        assertTrue(
            awaitCondition { shadowTts.lastSpokenText == "Second utterance" && ttsEngine.lastUtteranceId != firstId }
        )
        val secondId = captureLastUtteranceId()

        // Give the first request's former timeout window a chance to expire — must not harm second.
        delay(60)
        assertFalse(second.isCompleted)
        assertTrue(ttsEngine.isSpeaking.value)

        // Stale callbacks for firstId must not finish second.
        val listener = captureListener()
        listener.onDone(firstId)
        listener.onError(firstId, TextToSpeech.ERROR_OUTPUT)
        assertFalse(second.isCompleted)
        assertTrue(ttsEngine.isSpeaking.value)

        listener.onStart(secondId)
        listener.onDone(secondId)
        assertEquals(TtsResult.Success(), second.await())
        assertFalse(ttsEngine.isSpeaking.value)
    }

    // ---- Re-review MAJOR 1: Initial API client callTimeout initialized before construction ----

    @Test
    fun `constructor-built API client initializes overall callTimeout without requiring configureApi`() {
        val mock = MockWebServer().apply { start() }
        server = mock
        val constructed = TtsEngine(app, apiBaseUrl = mock.url("/v1").toString(), apiKey = "key")
        try {
            val expectedMs = (AudioApi.DEFAULT_SPEECH_CALL_TIMEOUT_SECONDS * 1000L).toInt()
            assertTrue("expected positive callTimeoutMillis", expectedMs > 0)
            assertEquals(expectedMs, constructed.audioApi?.callTimeoutMillis)
        } finally {
            constructed.shutdown()
        }
    }

    // ---- Re-review MAJOR 2: stop() between ownership check and _isSpeaking=true ----

    @Test
    fun `stop winning right before publishing isSpeaking never leaves isSpeaking stuck true`() = runBlocking {
        initAndroid()
        var fired = false
        ttsEngine.beforeMarkSpeakingHook = {
            if (!fired) {
                fired = true
                ttsEngine.stop()
            }
        }
        try {
            val result = ttsEngine.speakResult("Should be cancelled", AudioProvider.ANDROID)
            assertTrue("expected hook to fire", fired)
            assertEquals(TtsResult.Cancelled, result)
            assertFalse("isSpeaking must not be stuck true", ttsEngine.isSpeaking.value)
            assertNull("cancelled request must not queue tts.speak", shadowTts.lastSpokenText)
        } finally {
            ttsEngine.beforeMarkSpeakingHook = null
        }

        // Synchronize each iteration on beforeMarkSpeakingHook so stop() deterministically
        // races with ownership check / publishing isSpeaking = true without stalling on timeouts.
        val prevStartTimeout = ttsEngine.utteranceStartTimeoutMs
        ttsEngine.utteranceStartTimeoutMs = 200L
        try {
            repeat(20) { idx ->
                val reachedMark = java.util.concurrent.CountDownLatch(1)
                val releaseMark = java.util.concurrent.CountDownLatch(1)
                ttsEngine.beforeMarkSpeakingHook = {
                    reachedMark.countDown()
                    releaseMark.await(1, TimeUnit.SECONDS)
                }
                val job = async(Dispatchers.Default) {
                    ttsEngine.speakResult("Burst $idx", AudioProvider.ANDROID)
                }
                assertTrue(
                    "speakResult did not reach mark hook on iteration $idx",
                    reachedMark.await(1, TimeUnit.SECONDS)
                )
                val stopper = async(Dispatchers.Default) { ttsEngine.stop() }
                if (idx % 2 == 0) {
                    // Stop runs deterministically before requestLock sets _isSpeaking = true.
                    stopper.await()
                    releaseMark.countDown()
                } else {
                    // Concurrent race between stop() and publishing _isSpeaking = true.
                    releaseMark.countDown()
                    stopper.await()
                }
                val res = withTimeout(2_000) { job.await() }
                assertTrue(
                    "unexpected result on iteration $idx: $res",
                    res is TtsResult.Cancelled || res is TtsResult.Success || res is TtsResult.Failure
                )
                if (idx % 2 == 0) {
                    assertEquals("stop winning before mark must cancel", TtsResult.Cancelled, res)
                }
                assertFalse("isSpeaking stuck true after iteration $idx", ttsEngine.isSpeaking.value)
            }
        } finally {
            ttsEngine.beforeMarkSpeakingHook = null
            ttsEngine.utteranceStartTimeoutMs = prevStartTimeout
        }
    }

    // ---- Re-review MINOR 5: Per-request fallbackNotice survives later request clearing shared field ----

    @Test
    fun `TtsResult Success retains voice fallbackNotice even after a later request clears lastVoiceFallbackNotice`() =
        runBlocking {
            val frenchVoice = android.speech.tts.Voice(
                "fr-fr-x-other",
                Language.FRENCH.locale,
                android.speech.tts.Voice.QUALITY_HIGH,
                android.speech.tts.Voice.LATENCY_NORMAL,
                false,
                emptySet()
            )
            ShadowTextToSpeech.addVoice(frenchVoice)
            initAndroid()

            val first = async {
                ttsEngine.speakResult(
                    "Hello",
                    provider = AudioProvider.ANDROID,
                    language = Language.ENGLISH,
                    androidVoice = "fr-fr-x-other"
                )
            }
            assertTrue(awaitCondition { shadowTts.lastSpokenText == "Hello" && ttsEngine.lastUtteranceId != null })
            val id = captureLastUtteranceId()
            val listener = captureListener()
            listener.onStart(id)
            listener.onDone(id)
            // Wait until speakAndroidLocked finishes via a new claimRequest() that clears the shared field.
            delay(20)
            ttsEngine.speakResult("Clear", AudioProvider.NONE)
            assertNull(ttsEngine.lastVoiceFallbackNotice)

            val res = first.await() as TtsResult.Success
            assertTrue("expected fallback notice on per-request result", !res.fallbackNotice.isNullOrBlank())
            assertTrue(res.fallbackNotice!!.contains("fr-fr-x-other"))
        }
}
