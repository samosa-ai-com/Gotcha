package com.gotcha.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import com.gotcha.Channel
import com.gotcha.R
import com.gotcha.data.Settings
import com.gotcha.tools.CompanyInfoTool

/**
 * About: the hub for everything about who made this app and what using it
 * commits you to. Shaped like the settings home list rather than a content page,
 * so the two things underneath it — the company and the agreements — stay
 * separate reads instead of one long scroll.
 */
@Composable
fun AboutScreen(
    onBack: () -> Unit,
    onOpenPage: (SettingsPage) -> Unit,
    load: () -> Settings,
    onSave: ((Settings) -> Settings) -> Unit,
    checkUpdateOnOpen: Boolean = false,
    onUpdateCheckStarted: () -> Unit = {}
) {
    val overlay = rememberSettingsOverlayState()

    SettingsScaffold(title = stringResource(SettingsPage.ABOUT.title), onBack = onBack, overlay = overlay) {
        listOf(SettingsPage.ABOUT_SAMOSA, SettingsPage.LEGAL).forEach { page ->
            HorizontalDivider(thickness = 1.dp)
            SettingsNavRow(
                page = page,
                onClick = { onOpenPage(page) },
                modifier = Modifier.testTag(page.testTag)
            )
        }
        HorizontalDivider(thickness = 1.dp)
        AppUpdateSection(checkOnOpen = checkUpdateOnOpen, onCheckStarted = onUpdateCheckStarted)
        // The F-Droid build leaves the self-updater out, so there is nothing
        // to be notified about. The GitHub layout above is untouched.
        if (!Channel.isFdroid) {
            UpdateNotificationsToggle(load = load, onSave = onSave)
            HorizontalDivider(thickness = 1.dp)
        }
    }
}

/**
 * The company page: who Samosa AI is, what else they make, and how to reach them.
 *
 * The body is the same bundled asset the `about_samosa_ai` tool reads
 * ([CompanyInfoTool.ABOUT_ASSET]), so what the agent says about the company and
 * what this page shows cannot drift apart. It is rendered with the same small
 * Markdown pass the Legal page uses.
 */
@Composable
fun AboutSamosaScreen(
    context: Context,
    onBack: () -> Unit
) {
    val overlay = rememberSettingsOverlayState()
    val uriHandler = LocalUriHandler.current

    var aboutText by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        aboutText = readAsset(context, CompanyInfoTool.ABOUT_ASSET)
    }

    SettingsScaffold(title = stringResource(SettingsPage.ABOUT_SAMOSA.title), onBack = onBack, overlay = overlay) {
        Text(
            text = renderLegalMarkdown(aboutText ?: stringResource(R.string.loading)),
            style = MaterialTheme.typography.bodyMedium
        )

        HorizontalDivider(thickness = 1.dp)

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.about_open_in_your_browser),
                style = MaterialTheme.typography.titleMedium
            )
            LINKS.forEach { (label, url) ->
                LinkRow(label = stringResource(label), url = url, onOpen = uriHandler::openUri)
            }
        }
    }
}

@Composable
private fun LinkRow(label: String, url: String, onOpen: (String) -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(url) }
            .padding(vertical = 8.dp)
    )
}

/**
 * Kept here rather than parsed out of the asset: the asset is prose the agent
 * reads, and pulling tappable rows out of it would mean the page silently loses
 * links whenever the copy is reworded.
 */
private val LINKS = listOf(
    R.string.about_link_website to "https://samosa-ai.com",
    R.string.about_link_about_us to "https://samosa-ai.com/about-us",
    R.string.about_link_gotcha to "https://samosa-ai.com/gotcha",
    R.string.about_link_docs to "https://samosa-ai.com/gotcha/docs",
    R.string.about_link_pricing to "https://samosa-ai.com/pricing",
    R.string.about_link_blog to "https://blog.samosa-ai.com",
    R.string.about_link_github to "https://github.com/samosa-ai-com/Gotcha",
    R.string.about_link_email to "mailto:contact@samosa-ai.com"
)
