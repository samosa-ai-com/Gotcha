package com.gotcha.service

import android.os.Looper
import android.speech.SpeechRecognizer
import com.gotcha.agent.MessageKind
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.SttFailures
import com.gotcha.audio.VoiceInputPhase
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSpeechRecognizer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Call-window side of the recovery contract: a failed push-to-talk recording
 * stays visible (no auto-hide), Retry re-sends the same file, Cancel deletes it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallSessionVoiceFailureTest : CallSessionVoiceFailureTestBase() {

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
}
