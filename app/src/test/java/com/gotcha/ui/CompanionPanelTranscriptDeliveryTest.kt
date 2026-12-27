package com.gotcha.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.gotcha.R
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceInputPhase
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecordingState
import com.gotcha.audio.VoiceRecordingStore
import com.gotcha.data.Settings
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CompanionPanelTranscriptDeliveryTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var root: File
    private lateinit var store: VoiceRecordingStore

    @Before
    fun setUp() {
        root = File(application.filesDir, "panel_delivery_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun views(root: View): List<View> {
        val result = mutableListOf(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) result += views(root.getChildAt(i))
        }
        return result
    }

    private fun lastRoot(): View {
        val wm = application.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return (shadowOf(wm) as ShadowWindowManagerImpl).views.last()
    }

    private fun panelInput(): EditText = views(lastRoot()).filterIsInstance<EditText>().first()

    private fun newPanelCapture(voice: VoiceInputController) =
        voice.beginCapture(
            origin = VoiceOrigin.BALL_PANEL,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en"
        )!!.also { it.file.writeBytes(ByteArray(2048) { 4 }) }

    @Test
    fun `open originating panel receives transcript, acks delivery, and cleans up audio`() = runTest {
        val voice = VoiceInputController(store, { Settings() }, { application.stringLookup() }, this)
        val panel = ScreenCompanionPanelOverlay(application)
        panel.show("Prompt", "Answer")
        idle()
        val sessionId = panel.currentSessionId
        assertTrue(sessionId > 0L)

        val capture = newPanelCapture(voice)
        val recording = voice.markCaptured(capture, 1000, nextPhase = VoiceInputPhase.TRANSCRIBING)
        val gate = CompletableDeferred<Result<String>>()

        voice.transcribe(
            recording = recording,
            transcriber = { gate.await() },
            onDeliver = { text, ack -> panel.appendVoiceInputForSession(sessionId, text, ack) }
        )
        runCurrent()
        assertTrue("audio must remain while transcription is in flight", capture.file.isFile)

        gate.complete(Result.success("delivered on time"))
        advanceUntilIdle()
        // Before main-thread append executes, audio must still be on disk.
        assertTrue("audio must not be deleted before panel ack", capture.file.isFile)

        idle()
        assertEquals("delivered on time", panelInput().text.toString())
        assertFalse("audio should be deleted only after panel ack", capture.file.exists())
        assertTrue(store.list().isEmpty())
        assertNull(voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript)
        assertEquals(VoiceInputPhase.IDLE, voice.state(VoiceOrigin.BALL_PANEL).phase)

        panel.dismiss()
        idle()
    }

    @Test
    fun `dismiss during in-flight transcription preserves audio and transcript without appending to new panel`() = runTest {
        val voice = VoiceInputController(store, { Settings() }, { application.stringLookup() }, this)
        val panel = ScreenCompanionPanelOverlay(application)
        panel.show("First panel", "Answer 1")
        idle()
        val firstSession = panel.currentSessionId

        val capture = newPanelCapture(voice)
        val recording = voice.markCaptured(capture, 1000, nextPhase = VoiceInputPhase.TRANSCRIBING)
        val gate = CompletableDeferred<Result<String>>()

        voice.transcribe(
            recording = recording,
            transcriber = { gate.await() },
            onDeliver = { text, ack -> panel.appendVoiceInputForSession(firstSession, text, ack) }
        )
        runCurrent()

        // Close first panel while transcription is still running.
        panel.dismiss()
        idle()
        assertEquals(0L, panel.currentSessionId)

        // Open a brand new panel session before transcription completes.
        panel.show("Second panel", "Answer 2")
        idle()
        val secondSession = panel.currentSessionId
        assertNotEquals(firstSession, secondSession)

        gate.complete(Result.success("from first panel"))
        advanceUntilIdle()
        idle()

        // Must never silently append into the wrong panel session.
        assertEquals("", panelInput().text.toString())
        assertTrue("audio must remain until recovered or dismissed", capture.file.isFile)
        val stored = store.load(recording.id)!!
        assertEquals(VoiceRecordingState.TRANSCRIBED, stored.state)
        assertEquals("from first panel", stored.partialTranscript)
        val pending = voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript
        assertNotNull(pending)
        assertEquals("from first panel", pending!!.text)

        // Reopen card exposes Insert & Dismiss; Insert delivers into current session then deletes audio.
        panel.showPendingTranscript(
            text = pending.text,
            onInsert = {
                val target = panel.currentSessionId
                panel.appendVoiceInputForSession(target, pending.text) { delivered ->
                    if (delivered) voice.acknowledgeTranscript(pending.recordingId)
                }
            },
            onDismiss = { voice.cancel(pending.recordingId) }
        )
        idle()

        val cardTexts = views(lastRoot()).filterIsInstance<TextView>()
        assertNotNull(
            cardTexts.firstOrNull {
                it.text.toString() == application.getString(R.string.voice_saved_transcript_title) && it.isShown
            }
        )
        cardTexts.first { it.text.toString() == application.getString(R.string.voice_insert_transcript) && it.isShown }
            .performClick()
        idle()

        assertEquals("from first panel", panelInput().text.toString())
        assertFalse("audio should be deleted after user inserts and panel acks", capture.file.exists())
        assertTrue(store.list().isEmpty())
        assertNull(voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript)

        panel.dismiss()
        idle()
    }

    @Test
    fun `dismiss after delivery is posted but before main loop runs preserves transcript and audio`() = runTest {
        val voice = VoiceInputController(store, { Settings() }, { application.stringLookup() }, this)
        val panel = ScreenCompanionPanelOverlay(application)
        panel.show("Prompt", "Answer")
        idle()
        val sessionId = panel.currentSessionId

        val capture = newPanelCapture(voice)
        val recording = voice.markCaptured(capture, 1000)
        voice.deliverTranscript(recording, "race transcript") { text, ack ->
            panel.appendVoiceInputForSession(sessionId, text, ack)
        }
        // Dismiss before the posted append runnable executes on the main looper.
        panel.dismiss()
        idle()

        assertTrue(capture.file.isFile)
        assertEquals(VoiceRecordingState.TRANSCRIBED, store.load(recording.id)?.state)
        assertEquals("race transcript", voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript?.text)

        // Explicit Dismiss clears the preserved transcript and deletes audio.
        voice.cancel(recording.id)
        assertFalse(capture.file.exists())
        assertNull(voice.state(VoiceOrigin.BALL_PANEL).pendingTranscript)
    }
}
