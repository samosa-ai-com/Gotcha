package com.gotcha.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.gotcha.R
import com.gotcha.agent.PendingConfirmation
import com.gotcha.ui.theme.GotchaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The dialog's text is what the user approves, so a long one must scroll to its end above pinned buttons. */
@RunWith(AndroidJUnit4::class)
class ConfirmationDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val answers = mutableListOf<Boolean>()

    private fun string(id: Int) = InstrumentationRegistry.getInstrumentation().targetContext.getString(id)

    private fun show(description: String) {
        composeRule.setContent {
            GotchaTheme { ConfirmationDialog(PendingConfirmation(listOf("send_email"), description)) { answers += it } }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun longText_scrollsToTheEnd_withButtonsInReach() {
        show((1..200).joinToString("\n") { "Line $it" })

        composeRule.onNodeWithText(string(R.string.confirmation_more_below)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.chat_allow)).assertIsDisplayed()
        composeRule.onNodeWithText(string(R.string.chat_deny)).assertIsDisplayed()

        composeRule.onNodeWithTag("confirmation_text")
            .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 1_000_000f) }
        composeRule.waitForIdle()

        val range = composeRule.onNodeWithTag("confirmation_text").fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(range.maxValue(), range.value(), 0f)
        composeRule.onNodeWithText(string(R.string.confirmation_more_below)).assertDoesNotExist()

        composeRule.onNodeWithText(string(R.string.chat_deny)).performClick()
        assertEquals(listOf(false), answers)
    }

    @Test
    fun shortText_doesNotClaimThereIsMore() {
        show("Request to delete alarm \"Gym\" (#1).")
        composeRule.onNodeWithText(string(R.string.confirmation_more_below)).assertDoesNotExist()
    }
}
