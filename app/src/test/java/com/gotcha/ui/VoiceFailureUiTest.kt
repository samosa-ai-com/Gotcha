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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceFailureUiTest {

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
    fun `CallChatWindow shows concise single-line voice failure copy with honest actions`() {
        val window = CallChatWindow(context)
        window.show()
        idle()
        val root = lastRoot()

        val retryMsg = context.getString(R.string.voice_error_retry_or_cancel)
        var retried = false
        var cancelled = false
        window.showVoiceFailure(
            message = retryMsg,
            canRetry = true,
            onRetry = { retried = true },
            onCancel = { cancelled = true }
        )
        idle()

        val retryTexts = views(root).filterIsInstance<TextView>()
        val msgView = retryTexts.firstOrNull { it.text.toString() == retryMsg && it.isShown }
        assertNotNull(msgView)
        assertFalse(msgView!!.text.toString().contains('\n'))
        retryTexts.first { it.text.toString() == context.getString(R.string.voice_retry) && it.isShown }.performClick()
        retryTexts.first { it.text.toString() == context.getString(R.string.voice_cancel) && it.isShown }.performClick()
        assertTrue(retried)
        assertTrue(cancelled)
        assertNull(
            retryTexts.firstOrNull { it.text.toString() == context.getString(R.string.voice_use_partial) && it.isShown }
        )

        val emptyMsg = context.getString(R.string.voice_error_empty_recording)
        var tryAgain = false
        var usedPartial = false
        window.showVoiceFailure(
            message = emptyMsg,
            canRetry = false,
            onRetry = { tryAgain = true },
            onCancel = {},
            onUsePartial = { usedPartial = true }
        )
        idle()

        val emptyTexts = views(root).filterIsInstance<TextView>()
        assertNotNull(emptyTexts.firstOrNull { it.text.toString() == emptyMsg && it.isShown })
        assertNull(
            emptyTexts.firstOrNull {
                it.text.toString() == context.getString(R.string.voice_retry) && it.isShown
            }
        )
        emptyTexts.first {
            it.text.toString() == context.getString(R.string.voice_try_again) && it.isShown
        }.performClick()
        emptyTexts.first {
            it.text.toString() == context.getString(R.string.voice_use_partial) && it.isShown
        }.performClick()
        assertTrue(tryAgain)
        assertTrue(usedPartial)
        assertEquals(1, msgView.text.toString().lines().size)

        window.hide()
        idle()
    }

    @Test
    fun `ScreenCompanionPanelOverlay shows concise single-line voice failure copy with honest actions`() {
        val panel = ScreenCompanionPanelOverlay(context)
        panel.show("Prompt", "Answer")
        idle()
        val root = lastRoot()

        val retryMsg = context.getString(R.string.voice_error_retry_or_cancel)
        var retried = false
        var cancelled = false
        panel.showVoiceFailure(
            message = retryMsg,
            canRetry = true,
            onRetry = { retried = true },
            onCancel = { cancelled = true }
        )
        idle()

        val retryTexts = views(root).filterIsInstance<TextView>()
        val msgView = retryTexts.firstOrNull { it.text.toString() == retryMsg && it.isShown }
        assertNotNull(msgView)
        assertFalse(msgView!!.text.toString().contains('\n'))
        retryTexts.first { it.text.toString() == context.getString(R.string.voice_retry) && it.isShown }.performClick()
        retryTexts.first { it.text.toString() == context.getString(R.string.voice_cancel) && it.isShown }.performClick()
        assertTrue(retried)
        assertTrue(cancelled)
        assertNull(
            retryTexts.firstOrNull { it.text.toString() == context.getString(R.string.voice_use_partial) && it.isShown }
        )

        val recognizerMsg = context.getString(R.string.voice_error_try_again_or_cancel)
        var tryAgain = false
        var usedPartial = false
        panel.showVoiceFailure(
            message = recognizerMsg,
            canRetry = false,
            onRetry = { tryAgain = true },
            onCancel = {},
            onUsePartial = { usedPartial = true }
        )
        idle()

        val recTexts = views(root).filterIsInstance<TextView>()
        val recView = recTexts.firstOrNull { it.text.toString() == recognizerMsg && it.isShown }
        assertNotNull(recView)
        assertFalse(recView!!.text.toString().contains('\n'))
        assertNull(recTexts.firstOrNull { it.text.toString() == context.getString(R.string.voice_retry) && it.isShown })
        recTexts.first {
            it.text.toString() == context.getString(R.string.voice_try_again) && it.isShown
        }.performClick()
        recTexts.first {
            it.text.toString() == context.getString(R.string.voice_use_partial) && it.isShown
        }.performClick()
        assertTrue(tryAgain)
        assertTrue(usedPartial)

        panel.dismiss()
        idle()
    }
}
