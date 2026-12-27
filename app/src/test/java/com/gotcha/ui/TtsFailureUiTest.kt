package com.gotcha.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.gotcha.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsFailureUiTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun views(root: View): List<View> {
        val result = mutableListOf(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) result += views(root.getChildAt(i))
        }
        return result
    }

    private fun lastRoot(): View {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return (shadowOf(wm) as ShadowWindowManagerImpl).views.last()
    }

    @Test
    fun `panel speaker icon is service-owned and TTS failure card works independently of voice failure card`() {
        val panel = ScreenCompanionPanelOverlay(context)
        val readRequests = mutableListOf<String>()
        var stopCount = 0
        panel.onReadAloud = { readRequests += it }
        panel.onStopReadAloud = { stopCount++ }

        panel.show("Prompt", "Answer text")
        idle()
        val root = lastRoot()
        val all = views(root).filterIsInstance<TextView>()
        val speaker = all.first { it.text.toString() == "🔊" }

        // Clicking speaker must NOT optimistically flip icon to ⏹ before service confirms.
        speaker.performClick()
        idle()
        assertEquals(listOf("Answer text"), readRequests)
        assertEquals("🔊", speaker.text.toString())

        // Service transitions speaking true → false.
        panel.setSpeaking(true)
        idle()
        assertEquals("⏹", speaker.text.toString())
        assertEquals(context.getString(R.string.tts_panel_stop_reading), speaker.contentDescription)

        speaker.performClick()
        idle()
        assertEquals(1, stopCount)
        // Still owned by service until setSpeaking(false).
        assertEquals("⏹", speaker.text.toString())
        panel.setSpeaking(false)
        idle()
        assertEquals("🔊", speaker.text.toString())

        // Show voice failure AND TTS failure side by side without clobbering either.
        var voiceCancelled = false
        var ttsRetried = false
        var ttsSettings = false
        var ttsDismissed = false
        panel.showVoiceFailure("Mic failed", true, {}, { voiceCancelled = true })
        panel.showTtsFailure(
            message = "TTS is off",
            canRetry = true,
            onRetry = { ttsRetried = true },
            onDismiss = { ttsDismissed = true },
            onOpenSettings = { ttsSettings = true }
        )
        idle()
        val updated = views(root).filterIsInstance<TextView>()
        assertNotNull(updated.firstOrNull { it.text.toString() == "Mic failed" && it.isShown })
        val ttsMsg = updated.firstOrNull { it.text.toString() == "TTS is off" && it.isShown }
        assertNotNull(ttsMsg)

        val ttsCardGroup = ttsMsg!!.parent as ViewGroup
        val ttsButtons = views(ttsCardGroup).filterIsInstance<TextView>()
        ttsButtons.first { it.text.toString() == context.getString(R.string.tts_action_voice_settings) }.performClick()
        ttsButtons.first { it.text.toString() == context.getString(R.string.tts_action_retry) }.performClick()
        ttsButtons.first { it.text.toString() == context.getString(R.string.tts_action_dismiss) }.performClick()
        assertTrue(ttsSettings)
        assertTrue(ttsRetried)
        assertTrue(ttsDismissed)
        assertTrue(!voiceCancelled)

        panel.hideTtsFailure()
        idle()
        assertTrue(views(root).filterIsInstance<TextView>().none { it.text.toString() == "TTS is off" && it.isShown })
        panel.dismiss()
        idle()
    }

    @Test
    fun `CallChatWindow TTS failure card is independent of voice failure card and wires Retry and Dismiss`() {
        val window = CallChatWindow(context)
        window.show()
        idle()
        val root = lastRoot()

        var retried = false
        var dismissed = false
        window.showVoiceFailure("Saved recording failed", true, {}, {})
        window.showTtsFailure(
            "Server error",
            canRetry = true,
            onRetry = { retried = true },
            onDismiss = { dismissed = true }
        )
        idle()

        val texts = views(root).filterIsInstance<TextView>()
        assertNotNull(texts.firstOrNull { it.text.toString() == "Saved recording failed" && it.isShown })
        assertNotNull(texts.firstOrNull { it.text.toString() == "Server error" && it.isShown })

        texts.first { it.text.toString() == context.getString(R.string.tts_action_retry) }.performClick()
        texts.first { it.text.toString() == context.getString(R.string.tts_action_dismiss) }.performClick()
        assertTrue(retried)
        assertTrue(dismissed)

        window.hideTtsFailure()
        idle()
        assertTrue(views(root).filterIsInstance<TextView>().none { it.text.toString() == "Server error" && it.isShown })
        window.hide()
        idle()
    }
}
