package com.gotcha.service

import android.os.Looper
import com.gotcha.agent.MessageKind
import com.gotcha.audio.SttEngine
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceOrigin
import com.gotcha.i18n.stringLookup
import io.mockk.coEvery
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** stopAgent and endCall cancellation race tests split out of [CallSessionVoiceFailureTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallSessionVoiceCancellationTest : CallSessionVoiceFailureTestBase() {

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
