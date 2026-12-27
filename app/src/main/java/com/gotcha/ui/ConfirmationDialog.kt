package com.gotcha.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gotcha.R
import com.gotcha.agent.PendingConfirmation
import com.gotcha.ui.theme.SkinAlertDialog

/**
 * Allow or Deny for an action the agent wants to take. The user approves what the text says,
 * so all of it can be read: it scrolls between the title and the pinned buttons, and a line
 * under it says so for as long as some of it is still out of sight.
 */
@Composable
fun ConfirmationDialog(pending: PendingConfirmation, onConfirm: (Boolean) -> Unit) {
    val scroll = rememberScrollState()
    // Until the first layout the scroll range is unknown and reads as endless.
    val moreBelow = scroll.maxValue != Int.MAX_VALUE && scroll.canScrollForward
    SkinAlertDialog(
        onDismissRequest = { onConfirm(false) },
        title = { Text(stringResource(R.string.chat_allow_these_actions)) },
        text = {
            Column {
                Text(
                    stringResource(R.string.chat_wants_to_run, pending.description),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .testTag("confirmation_text")
                        .verticalScroll(scroll)
                )
                if (moreBelow) {
                    Text(
                        stringResource(R.string.confirmation_more_below),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(true) }) { Text(stringResource(R.string.chat_allow)) }
        },
        dismissButton = {
            TextButton(onClick = { onConfirm(false) }) { Text(stringResource(R.string.chat_deny)) }
        }
    )
}
