package com.gotcha.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.gotcha.R
import com.gotcha.agent.ChatUiState
import com.gotcha.service.CallState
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceTranscribingUiTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        setAnimatorScale(1f)
    }

    @After
    fun tearDown() {
        setAnimatorScale(1f)
    }

    private fun setAnimatorScale(scale: Float) {
        Settings.Global.putFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            scale
        )
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun views(root: View): List<View> {
        val result = mutableListOf(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                result += views(root.getChildAt(i))
            }
        }
        return result
    }

    private fun lastAddedRoot(): View {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return (shadowOf(wm) as ShadowWindowManagerImpl).views.last()
    }

    // ---- TranscribingRingDrawable ----

    @Test
    fun `ring drawable animates when active and enabled and stops when cleared`() {
        val drawable = TranscribingRingDrawable(color = Color.CYAN, animationsEnabled = { true })
        drawable.setBounds(0, 0, 80, 80)

        drawable.active = true
        assertTrue(drawable.isAnimating)

        drawable.active = false
        assertFalse(drawable.isAnimating)
    }

    @Test
    fun `ring drawable stays static when animations are disabled`() {
        val drawable = TranscribingRingDrawable(color = Color.MAGENTA, animationsEnabled = { false })
        drawable.setBounds(0, 0, 80, 80)

        drawable.active = true
        assertFalse(drawable.isAnimating)
    }

    @Test
    fun `ring drawable draws cleanly at any angle`() {
        val drawable = TranscribingRingDrawable(color = Color.argb(180, 0, 229, 255), animationsEnabled = { false })
        drawable.setBounds(0, 0, 80, 80)
        drawable.active = true
        val canvas = Canvas(Bitmap.createBitmap(80, 80, Bitmap.Config.ARGB_8888))
        for (angle in listOf(-90f, 0f, 90f, 180f, 270f, 359f)) {
            drawable.rotationDeg = angle
            drawable.draw(canvas)
        }
    }

    // ---- ChatScreen action mode selection ----

    @Test
    fun `composerActionMode shows TRANSCRIBING over idle mic and send even with text`() {
        assertEquals(
            ComposerActionMode.MIC,
            composerActionMode(ChatUiState(), input = "", hasAttachments = false, isEditing = false)
        )
        assertEquals(
            ComposerActionMode.STOP_RECORDING,
            composerActionMode(ChatUiState(isRecording = true), input = "", hasAttachments = false, isEditing = false)
        )
        assertEquals(
            ComposerActionMode.TRANSCRIBING,
            composerActionMode(
                ChatUiState(isTranscribing = true),
                input = "",
                hasAttachments = false,
                isEditing = false
            )
        )
        assertEquals(
            ComposerActionMode.TRANSCRIBING,
            composerActionMode(
                ChatUiState(isTranscribing = true),
                input = "existing draft",
                hasAttachments = false,
                isEditing = false
            )
        )
        assertEquals(
            ComposerActionMode.SEND,
            composerActionMode(
                ChatUiState(isTranscribing = false),
                input = "transcribed words",
                hasAttachments = false,
                isEditing = false
            )
        )
        assertEquals(
            ComposerActionMode.STOP_RECORDING,
            composerActionMode(
                ChatUiState(isListening = true, isTranscribing = true),
                input = "",
                hasAttachments = false,
                isEditing = false
            )
        )
        assertEquals(
            ComposerActionMode.STOP_AGENT,
            composerActionMode(
                ChatUiState(isBusy = true, isRecording = true, isTranscribing = true),
                input = "",
                hasAttachments = false,
                isEditing = false
            )
        )
    }

    // ---- ScreenCompanionPanelOverlay ----

    @Test
    fun `companion panel mic distinguishes recording, transcribing, and idle states`() {
        val overlay = ScreenCompanionPanelOverlay(context)
        var starts = 0
        overlay.onStartVoiceInput = { starts++ }
        overlay.show("Prompt", "Result")
        idle()

        val root = lastAddedRoot()
        val mic = views(root).filterIsInstance<TextView>()
            .first { it.contentDescription == context.getString(R.string.chat_voice_input) }
        val ringView = views(root).first { it.background is TranscribingRingDrawable }
        val ring = ringView.background as TranscribingRingDrawable

        assertEquals("🎤", mic.text.toString())
        assertTrue(mic.isEnabled)
        assertNull(mic.stateDescription)
        assertEquals(View.GONE, ringView.visibility)
        assertFalse(ring.active)

        overlay.setListening(true)
        idle()
        assertEquals("⏺", mic.text.toString())
        assertEquals(context.getString(R.string.chat_stop_recording), mic.contentDescription)
        assertEquals(View.GONE, ringView.visibility)
        assertFalse(ring.active)

        overlay.setListening(false)
        overlay.setTranscribing(true)
        idle()
        assertEquals("🎤", mic.text.toString())
        assertNotEquals("⏺", mic.text.toString())
        assertFalse(mic.isEnabled)
        assertFalse(mic.isClickable)
        assertEquals(context.getString(R.string.chat_voice_input), mic.contentDescription)
        assertEquals(context.getString(R.string.chat_transcribing), mic.stateDescription)
        assertEquals(View.VISIBLE, ringView.visibility)
        assertTrue(ring.active)
        assertTrue(
            "expected ring animator to run or advance rotation (isAnimating=${ring.isAnimating}, rot=${ring.rotationDeg})",
            ring.isAnimating || ring.rotationDeg != -90f
        )
        mic.performClick()
        assertEquals("tapping while transcribing must not start recording", 0, starts)

        // Closing stops the animator and resets rotation; reopening restores the busy UI.
        overlay.dismiss()
        idle()
        assertFalse(ring.isAnimating)
        assertEquals(-90f, ring.rotationDeg, 0f)

        overlay.show("Prompt", "Result")
        idle()
        val reopenedRoot = lastAddedRoot()
        val reopenedMic = views(reopenedRoot).filterIsInstance<TextView>()
            .first { it.contentDescription == context.getString(R.string.chat_voice_input) }
        val reopenedRingView = views(reopenedRoot).first { it.background is TranscribingRingDrawable }
        val reopenedRing = reopenedRingView.background as TranscribingRingDrawable
        assertFalse(reopenedMic.isEnabled)
        assertEquals(View.VISIBLE, reopenedRingView.visibility)
        assertTrue(reopenedRing.active)
        assertTrue(reopenedRing.isAnimating || reopenedRing.rotationDeg != -90f)

        overlay.setTranscribing(false)
        idle()
        assertTrue(reopenedMic.isEnabled)
        assertTrue(reopenedMic.isClickable)
        assertNull(reopenedMic.stateDescription)
        assertEquals(View.GONE, reopenedRingView.visibility)
        assertFalse(reopenedRing.active)
        assertFalse(reopenedRing.isAnimating)
        assertEquals(-90f, reopenedRing.rotationDeg, 0f)

        overlay.dismiss()
        idle()
    }

    @Test
    fun `companion panel respects disabled animations while still showing busy ring`() {
        setAnimatorScale(0f)
        val overlay = ScreenCompanionPanelOverlay(context)
        overlay.show("Prompt", "Result")
        overlay.setTranscribing(true)
        idle()

        val root = lastAddedRoot()
        val ringView = views(root).first { it.background is TranscribingRingDrawable }
        val ring = ringView.background as TranscribingRingDrawable
        assertEquals(View.VISIBLE, ringView.visibility)
        assertTrue(ring.active)
        assertFalse(ring.isAnimating)
        assertEquals(-90f, ring.rotationDeg, 0f)

        overlay.dismiss()
        idle()
    }

    // ---- CallChatWindow ----

    @Test
    fun `call window shows transcribing ring and blocks taps on stop and retry`() {
        setAnimatorScale(0f) // deterministic swaps without ticking ValueAnimator
        val window = CallChatWindow(context)
        var starts = 0
        var interrupts = 0
        window.onStartMic = { starts++ }
        window.onInterrupt = { interrupts++ }
        window.show()
        window.setState(CallState.LISTENING)
        idle()

        val root = lastAddedRoot()
        val all = views(root)
        val actionBtn = all.filterIsInstance<TextView>()
            .first { it.contentDescription == context.getString(R.string.chat_stop_recording) }
        val pill = all.filterIsInstance<TextView>()
            .first { it.text == context.getString(R.string.call_status_listening) }
        val layers = actionBtn.background as android.graphics.drawable.LayerDrawable
        val ring = (0 until layers.numberOfLayers)
            .map { layers.getDrawable(it) }
            .filterIsInstance<TranscribingRingDrawable>()
            .first()
        assertNotNull(ring)
        assertEquals("⏹", actionBtn.text.toString())
        assertFalse(ring.active)

        // Post-stop transcription while call state is THINKING.
        window.setState(CallState.THINKING)
        window.setTranscribing(true)
        idle()
        assertEquals("🎤", actionBtn.text.toString())
        assertEquals(context.getString(R.string.chat_transcribing), pill.text.toString())
        assertEquals(context.getString(R.string.chat_transcribing), actionBtn.stateDescription)
        assertFalse(actionBtn.isEnabled)
        assertTrue(ring.active)

        // Retry transcription while call state is READY.
        window.setState(CallState.READY)
        idle()
        assertEquals(context.getString(R.string.chat_transcribing), pill.text.toString())
        assertTrue(ring.active)
        assertFalse(actionBtn.isEnabled)

        // Tapping the action button area while transcribing fires neither start nor interrupt.
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.AT_MOST)
        )
        root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        val row = actionBtn.parent as View
        val x = row.left + (actionBtn.left + actionBtn.right) / 2f
        val y = row.top + (actionBtn.top + actionBtn.bottom) / 2f
        val container = row.parent as View
        container.dispatchTouchEvent(MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, x, y, 0))
        container.dispatchTouchEvent(MotionEvent.obtain(0L, 10L, MotionEvent.ACTION_UP, x, y, 0))
        assertEquals(0, starts)
        assertEquals(0, interrupts)

        // Hands-free retry keeps the transcribing button visible until cleared.
        window.setHandsFree(true)
        idle()
        assertEquals(View.VISIBLE, actionBtn.visibility)
        assertEquals(context.getString(R.string.chat_transcribing), pill.text.toString())

        window.setTranscribing(false)
        idle()
        assertFalse(ring.active)
        assertTrue(actionBtn.isEnabled)
        assertNull(actionBtn.stateDescription)
        assertEquals(View.GONE, actionBtn.visibility)

        // Push-to-talk returns to normal mic icon after transcribing clears.
        window.setHandsFree(false)
        idle()
        assertEquals(View.VISIBLE, actionBtn.visibility)
        assertEquals("🎤", actionBtn.text.toString())
        assertEquals(context.getString(R.string.chat_voice_input), actionBtn.contentDescription)

        window.hide()
        idle()
        assertFalse(ring.isAnimating)
    }
}
