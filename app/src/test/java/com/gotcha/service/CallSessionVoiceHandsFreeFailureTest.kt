package com.gotcha.service

import android.os.Looper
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
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.i18n.stringLookup
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.spyk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Hands-free voice transcription and failure recovery tests split out of [CallSessionVoiceFailureTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CallSessionVoiceHandsFreeFailureTest : CallSessionVoiceFailureTestBase() {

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
}
