package com.gotcha.ui

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.gotcha.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowWindowManagerImpl

/** The card asks the user to approve its text, so all of it must be readable and both answers reachable. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConfirmationOverlayTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val screenHeight = context.resources.displayMetrics.heightPixels

    private fun shownCard(summary: String): View {
        ConfirmationOverlay(context).show(summary, onAllow = {}, onDeny = {})
        shadowOf(Looper.getMainLooper()).idle()
        val windows = shadowOf(context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            as ShadowWindowManagerImpl
        return windows.views.last().also { layOut(it) }
    }

    private fun layOut(card: View) {
        val width = (320 * context.resources.displayMetrics.density).toInt()
        // Twice: the line under the text appears after the first pass.
        repeat(2) {
            card.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenHeight, View.MeasureSpec.AT_MOST)
            )
            card.layout(0, 0, card.measuredWidth, card.measuredHeight)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    private fun View.all(): List<View> =
        listOf(this) + ((this as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { g.getChildAt(it).all() } }.orEmpty())

    private fun View.text(id: Int): TextView =
        all().filterIsInstance<TextView>().single { it.text.toString() == context.getString(id) }

    private fun View.bottomInCard(card: View): Int {
        val rect = android.graphics.Rect(0, 0, width, height)
        (card as ViewGroup).offsetDescendantRectToMyCoords(this, rect)
        return rect.bottom
    }

    @Test
    fun `a long text scrolls to its end with both buttons on screen`() {
        val card = shownCard((1..200).joinToString("\n") { "Line $it" })
        val scroll = card.all().filterIsInstance<ScrollView>().single()

        listOf(R.string.action_allow, R.string.action_deny).forEach { id ->
            val button = card.text(id)
            assertTrue("a button must keep its height", button.height > 0)
            assertTrue("a button must stay on screen", button.bottomInCard(card) <= screenHeight)
        }
        assertTrue("the text must scroll", scroll.canScrollVertically(1))
        assertEquals(View.VISIBLE, card.text(R.string.confirmation_more_below).visibility)

        scroll.scrollTo(0, scroll.getChildAt(0).height)
        layOut(card)

        assertFalse("the end must be reachable", scroll.canScrollVertically(1))
        assertEquals(View.GONE, card.text(R.string.confirmation_more_below).visibility)
    }

    @Test
    fun `a short text does not claim there is more`() {
        val card = shownCard("Request to delete alarm \"Gym\" (#1).")
        assertFalse(card.all().filterIsInstance<ScrollView>().single().canScrollVertically(1))
        assertEquals(View.GONE, card.text(R.string.confirmation_more_below).visibility)
    }
}
