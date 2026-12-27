package com.gotcha.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Explore
import androidx.compose.material.icons.outlined.Feedback
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gotcha.Channel
import com.gotcha.R
import com.gotcha.audio.AndroidSpeechQuery
import com.gotcha.audio.AndroidSpeechStatus
import com.gotcha.audio.AudioModel
import com.gotcha.audio.AudioModelDiscoveryResult
import com.gotcha.audio.VoiceTestResult
import com.gotcha.data.FeedbackChannel
import com.gotcha.data.Settings
import com.gotcha.i18n.Language
import com.gotcha.i18n.stringLookup
import com.gotcha.ui.tour.TourAnchor
import com.gotcha.ui.tour.tourAnchor
import kotlinx.coroutines.delay

/**
 * Settings, shaped like the system Settings app: a home list of categories in
 * headed groups, each opening its own page ([SettingsPage]), Back returning to
 * the list.
 *
 * Every page saves through [onSave]'s mutator, writing only the fields it owns.
 */
/** How long a search highlight waits for its field before lapsing unshown. */
private const val HIGHLIGHT_LAPSE_MS = 3_000L

@Composable
fun SettingsScreen(
    /** Reads the persisted settings. Each page calls it on entry, so a page always
     *  opens on current storage rather than on a snapshot taken when Settings did. */
    load: () -> Settings,
    /**
     * Persists one page's fields. The page supplies a mutator that copies *only*
     * the fields it owns onto the freshly-loaded [Settings], so saving on one
     * page can't drag another page's half-typed edits into storage with it.
     */
    onSave: ((Settings) -> Settings) -> Unit,
    onTestConnection: suspend (Settings) -> Result<String>,
    onClearLlmCache: () -> Unit,
    onClearDebugScreenshots: () -> Unit,
    onBack: () -> Unit,
    /** Applies appearance changes to the running activity, without a restart. */
    onAppearanceChange: (Settings) -> Unit = {},
    onRefreshAudioModels: suspend (Settings) -> AudioModelDiscoveryResult = {
        AudioModelDiscoveryResult()
    },
    onRefreshImageModels: suspend (Settings) -> Result<List<String>> = {
        Result.failure(Exception("Not available"))
    },
    onRefreshChatModels: suspend (Settings) -> Result<List<String>> = {
        Result.failure(Exception("Not available"))
    },
    /** The Samosa AI plan's models, or null when nothing is locked; see [com.gotcha.auth.ModelAccess]. */
    onFetchAllowedModels: suspend () -> Set<String>? = { null },
    /** Runs the Samosa Google Sign-In flow; returns (email, sessionToken) or an error. */
    onSamosaSignIn: suspend () -> Result<Pair<String, String>> = {
        Result.failure(Exception("Not available"))
    },
    /** Google sign-in when the account website is the main sign-in; null when Google is the only one. */
    onSamosaSignInWithGoogle: (suspend () -> Result<Pair<String, String>>)? = null,
    /** Fires when the Samosa session changed outside a screen's own sign-in or sign-out. */
    samosaSessionChanges: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow(),
    /**
     * Forces a fetch of the server-messages feed (notifications). Bypasses
     * the 6h gate. Returns the new last-fetched-at timestamp (ms), or null
     * if the sync failed. The screen uses this to refresh its "Last synced"
     * label without an extra round-trip through the Settings repo.
     */
    onSyncServerMessages: suspend () -> Long? = { null },
    /**
     * Speaks the call-started phrase through the host's TTS engine and reports
     * whether the requested language was actually used. Returning null means
     * TTS isn't configured and the button should be a no-op. The default
     * (synchronous, always-true) lets callers ignore voice testing.
     */
    /** Speaks a test phrase using the selected provider/draft settings and reports its actual outcome. */
    onTestVoice: suspend (Language, Settings) -> VoiceTestResult = { _, _ -> VoiceTestResult.Cancelled },
    /** Android Built-in's engines and what they can do for a language, for the Language and Speech pages. */
    onCheckAndroidSpeech: suspend (AndroidSpeechQuery) -> AndroidSpeechStatus = { AndroidSpeechStatus() },
    packageName: String = "",
    /**
     * Whether the assistive-ball service is currently running. Not read from
     * [load]: the ball can also be dismissed from its own overlay, which stops
     * the service directly, and the switch has to follow that.
     */
    assistiveBallEnabled: Boolean = false,
    /** Asks the host to start or stop the assistive ball. May be refused (no
     *  overlay permission), in which case [assistiveBallEnabled] stays false. */
    onToggleAssistiveBall: (Boolean) -> Unit = {},
    /** Replays the guided setup from the beginning. */
    onStartTour: () -> Unit = {},
    /** Opens the in-app feedback consent sheet (hidden when no form is configured). */
    onSendFeedback: () -> Unit = {},
    /** Leaves Settings for chat [String], e.g. the one a scheduled task's run went into. */
    onOpenChat: (String) -> Unit = {},
    /** Opens the system picker to import chats (Settings ▸ Chats). */
    onImportChats: () -> Unit = {},
    /** Backs up every chat through the system save picker (Settings ▸ Chats). */
    onBackupAllChats: () -> Unit = {},
    /**
     * Which sub-page is open; null is the home list.
     *
     * Hoisted rather than kept here because two things outside this screen need
     * it: the unconfigured first run opens straight on AI Configuration, and the
     * feature tour has to know which page the user is looking at — and to be
     * able to walk them to the next one.
     */
    page: SettingsPage? = null,
    onPageChange: (SettingsPage?) -> Unit = {},
    /**
     * The [SettingsField.testTag] a search result opened [page] on, or null.
     * Hoisted beside [page] because both change in the one tap; cleared through
     * [onHighlightConsumed] once the page has shown it, and by the host on any
     * other page change, so Back never returns to a stale highlight.
     */
    highlightField: String? = null,
    onHighlightConsumed: () -> Unit = {},
    /** Opens a page from a search result, pointed at the field the query named. */
    onOpenSearchResult: (SettingsPage, String?) -> Unit = { target, _ -> onPageChange(target) },
    /**
     * True when About should check for an update as it opens: an update
     * notification was tapped (issue #126). Cleared through [onUpdateCheckStarted].
     */
    checkUpdateOnOpen: Boolean = false,
    onUpdateCheckStarted: () -> Unit = {},
    /** The signed-in Samosa account's display name, or null when signed out. */
    accountName: String? = null,
    /** Opens the Account screen, from the card at the top of the home list. */
    onOpenAccount: () -> Unit = {},
    /** Opens the Connectors screen, from Settings ▸ Skills and connectors. */
    onOpenConnectors: () -> Unit = {}
) {
    // Back leaves the sub-page for whatever it hangs off — its hub if it has one,
    // the home list otherwise. Only the list itself exits Settings.
    val backToHome = { onPageChange(page?.parentPage?.invoke()) }

    // Kept out here, not in SettingsHome: the home list leaves composition while a
    // page is open, and coming back should land on the row that was tapped rather
    // than at the top of the list.
    val homeScroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }

    if (page != null) BackHandler(onBack = backToHome)

    // A field the page never shows — the OTP switch while proactive offers are
    // off, the API key while Samosa is the provider — has nothing to consume the
    // highlight, so it lapses on its own rather than waiting for a later visit.
    LaunchedEffect(page, highlightField) {
        if (highlightField != null) {
            delay(HIGHLIGHT_LAPSE_MS)
            onHighlightConsumed()
        }
    }
    // Leaving Settings altogether ends the visit the highlight belonged to.
    DisposableEffect(Unit) { onDispose { onHighlightConsumed() } }
    val highlight = remember(page, highlightField) {
        SettingsHighlight(
            field = page?.let { p -> highlightField?.let { settingsFieldFor(p, it) } },
            onConsumed = onHighlightConsumed
        )
    }

    CompositionLocalProvider(LocalSettingsHighlight provides highlight) {
        // A touch hands the page back to the user: a highlighted field stops
        // being pulled into view (see [settingsHighlight]).
        Box(
            Modifier.pointerInput(highlight) {
                awaitPointerEventScope {
                    while (true) {
                        awaitPointerEvent(PointerEventPass.Initial)
                        highlight.userTouched = true
                    }
                }
            }
        ) {
            when (page) {
                SettingsPage.APPEARANCE -> AppearanceScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome,
                    onApply = onAppearanceChange
                )
                SettingsPage.PERSONAL_INFO -> PersonalInfoScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome
                )
                SettingsPage.CHATS -> ChatsScreen(
                    onBack = backToHome,
                    onImportChats = onImportChats,
                    onBackupAllChats = onBackupAllChats,
                    onClearLlmCache = onClearLlmCache,
                    onClearDebugScreenshots = onClearDebugScreenshots
                )
                SettingsPage.LANGUAGE -> LanguageScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome
                )
                SettingsPage.AI_CONFIG -> AiConfigScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome,
                    onTestConnection = onTestConnection,
                    onRefreshChatModels = onRefreshChatModels,
                    onRefreshImageModels = onRefreshImageModels,
                    onFetchAllowedModels = onFetchAllowedModels,
                    onSamosaSignIn = onSamosaSignIn,
                    onSamosaSignInWithGoogle = onSamosaSignInWithGoogle,
                    samosaSessionChanges = samosaSessionChanges
                )
                SettingsPage.SPEECH -> SpeechScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome,
                    onRefreshAudioModels = onRefreshAudioModels,
                    onFetchAllowedModels = onFetchAllowedModels,
                    onSamosaSignIn = onSamosaSignIn,
                    onSamosaSignInWithGoogle = onSamosaSignInWithGoogle,
                    samosaSessionChanges = samosaSessionChanges,
                    onTestVoice = onTestVoice,
                    onCheckAndroidSpeech = onCheckAndroidSpeech
                )
                SettingsPage.PERMISSIONS -> PermissionsScreen(
                    packageName = packageName,
                    onBack = backToHome,
                    onOpenTermuxSetup = { onPageChange(SettingsPage.TERMUX) }
                )
                SettingsPage.PRIVACY -> PrivacyScreen(
                    onBack = backToHome,
                    onOpenPage = onPageChange
                )
                SettingsPage.SHELL -> ShellHubScreen(
                    onBack = backToHome,
                    onOpenPage = onPageChange
                )
                // The F-Droid build leaves Gotcha Shell out: anything still
                // navigating to its pages lands on Termux instead.
                SettingsPage.LINUX_SHELL -> if (Channel.isFdroid) {
                    TermuxSetupScreen(onBack = backToHome)
                } else {
                    LinuxShellScreen(
                        onBack = backToHome,
                        onOpenTerminal = { onPageChange(SettingsPage.LINUX_TERMINAL) }
                    )
                }
                SettingsPage.LINUX_TERMINAL -> if (Channel.isFdroid) {
                    TermuxSetupScreen(onBack = backToHome)
                } else {
                    TerminalScreen(onBack = backToHome)
                }
                SettingsPage.TERMUX -> TermuxSetupScreen(onBack = backToHome)
                SettingsPage.SKILLS_AND_CONNECTORS -> SkillsHubScreen(
                    onBack = backToHome,
                    onOpenPage = onPageChange,
                    onOpenConnectors = onOpenConnectors
                )
                SettingsPage.SKILLS -> SkillsScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome
                )
                SettingsPage.SCHEDULED_TASKS -> ScheduledTasksScreen(
                    onBack = backToHome,
                    onOpenChat = onOpenChat
                )
                SettingsPage.PROACTIVE -> ProactiveScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome
                )
                SettingsPage.ASSISTIVE_BALL -> AssistiveBallScreen(
                    load = load,
                    onSave = onSave,
                    enabled = assistiveBallEnabled,
                    onToggle = onToggleAssistiveBall,
                    onBack = backToHome
                )
                SettingsPage.NOTIFICATIONS -> NotificationsScreen(
                    load = load,
                    onSave = onSave,
                    onBack = backToHome,
                    onSyncServerMessages = onSyncServerMessages
                )
                SettingsPage.ABOUT -> AboutScreen(
                    onBack = backToHome,
                    onOpenPage = onPageChange,
                    load = load,
                    onSave = onSave,
                    checkUpdateOnOpen = checkUpdateOnOpen,
                    onUpdateCheckStarted = onUpdateCheckStarted
                )
                SettingsPage.ABOUT_SAMOSA -> AboutSamosaScreen(
                    context = androidx.compose.ui.platform.LocalContext.current,
                    onBack = backToHome
                )
                SettingsPage.LEGAL -> LegalScreen(
                    context = androidx.compose.ui.platform.LocalContext.current,
                    load = load,
                    onSave = onSave,
                    onBack = backToHome
                )
                null -> SettingsHome(
                    scrollState = homeScroll,
                    accountName = accountName,
                    onOpenAccount = onOpenAccount,
                    onBack = onBack,
                    onOpenPage = onPageChange,
                    onOpenSearchResult = onOpenSearchResult,
                    onStartTour = onStartTour,
                    onSendFeedback = onSendFeedback
                )
            }
        }
    }
}

/**
 * The settings home list: one row per sub-page, plus the way back into the tour.
 *
 * With 15 pages between them holding well over a hundred controls, the list on
 * its own answers "where is the setting for X?" with a scroll and a guess, so a
 * search field sits pinned above it. A query replaces the list with matching
 * pages — including the ones nested inside a hub, which the list never shows —
 * and an empty query leaves the list exactly as it was.
 */
@Composable
private fun SettingsHome(
    scrollState: ScrollState,
    accountName: String?,
    onOpenAccount: () -> Unit,
    onBack: () -> Unit,
    onOpenPage: (SettingsPage) -> Unit,
    onOpenSearchResult: (SettingsPage, String?) -> Unit,
    onStartTour: () -> Unit,
    onSendFeedback: () -> Unit
) {
    val overlay = rememberSettingsOverlayState()
    var query by rememberSaveable { mutableStateOf("") }
    // Results scroll on their own, from the top for every query: sharing the
    // list's offset would open them part-way down, first matches off screen.
    // The list keeps its place for when the query is cleared.
    val resultsScroll = rememberScrollState()
    LaunchedEffect(query) { resultsScroll.scrollTo(0) }

    // Opening a page ends the search: coming back to a list still filtered by a
    // query typed minutes ago reads as a list that has lost most of its rows.
    val openPage = { page: SettingsPage ->
        query = ""
        onOpenPage(page)
    }
    val openResult = { result: SettingsSearchResult ->
        query = ""
        onOpenSearchResult(result.page, result.field?.testTag)
    }

    SettingsScaffold(
        title = stringResource(R.string.settings_title),
        onBack = onBack,
        overlay = overlay,
        scrollState = if (query.isBlank()) scrollState else resultsScroll,
        header = { SettingsSearchField(query = query, onQueryChange = { query = it }) }
    ) {
        if (query.isBlank()) {
            SettingsHomeRows(
                accountName = accountName,
                onOpenAccount = onOpenAccount,
                onOpenPage = openPage,
                onStartTour = onStartTour,
                onSendFeedback = onSendFeedback
            )
        } else {
            SettingsSearchResults(query = query, onOpenResult = openResult)
        }
    }
}

/** The search field pinned above the home list. */
@Composable
private fun SettingsSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_search"),
        singleLine = true,
        placeholder = { Text(stringResource(R.string.settings_search_hint)) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(
                    onClick = { onQueryChange("") },
                    modifier = Modifier.testTag("settings_search_clear")
                ) { Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.settings_search_clear)) }
            }
        }
    )
}

/**
 * The unfiltered list: the account card, then every top-level page under its
 * [SettingsGroup] heading. The help section leads with the tour and feedback
 * rows, which run something rather than open a page, and ends on About.
 */
@Composable
private fun ColumnScope.SettingsHomeRows(
    accountName: String?,
    onOpenAccount: () -> Unit,
    onOpenPage: (SettingsPage) -> Unit,
    onStartTour: () -> Unit,
    onSendFeedback: () -> Unit
) {
    SettingsAccountCard(accountName = accountName, onClick = onOpenAccount)
    SettingsGroup.entries.forEach { group ->
        SettingsGroupCard(title = stringResource(group.title)) {
            var first = true
            if (group == SettingsGroup.HELP) {
                FeatureTourRow(onClick = onStartTour)
                // Only rendered when the form URL is configured at build time
                // (gitignored FEEDBACK_* config).
                if (FeedbackChannel.isConfigured()) {
                    SettingsGroupDivider()
                    FeedbackRow(onClick = onSendFeedback)
                }
                first = false
            }
            SettingsPage.topLevel.filter { it.group == group }.forEach { entry ->
                if (!first) SettingsGroupDivider()
                first = false
                SettingsNavRow(
                    page = entry,
                    onClick = { onOpenPage(entry) },
                    summaryMaxLines = 1,
                    horizontalPadding = 16.dp,
                    modifier = Modifier
                        .testTag(entry.testTag)
                        .then(entry.tourAnchorModifier())
                )
            }
        }
    }
}

/**
 * The Samosa account at the top of the list: who is signed in, or an invitation
 * to sign in. Opens the same Account screen as the drawer's account row.
 */
@Composable
private fun SettingsAccountCard(accountName: String?, onClick: () -> Unit) {
    OutlinedCard(
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_account_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (accountName != null) {
                AccountAvatar(accountName, size = 40)
            } else {
                Icon(
                    Icons.Outlined.AccountCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(40.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = accountName ?: stringResource(R.string.samosa_sign_in_website),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        if (accountName != null) {
                            R.string.settings_account_summary_signed_in
                        } else {
                            R.string.settings_account_summary_signed_out
                        }
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(text = "›", style = MaterialTheme.typography.titleLarge)
        }
    }
}

/**
 * Pages matching the query. Rows keep their home-list [SettingsPage.testTag] so
 * a result is the same row by every name the tour and the tests know it by; a
 * nested page shows its hub in the label instead of a tour anchor it would be
 * spotlighting in the wrong place, and a result that named one control ends
 * its label with that control — which is where the page will open.
 */
@Composable
private fun SettingsSearchResults(query: String, onOpenResult: (SettingsSearchResult) -> Unit) {
    val text = LocalContext.current.stringLookup()
    val results = filterSettings(query, text)
    if (results.isEmpty()) {
        Text(
            text = stringResource(R.string.settings_search_empty, query),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 24.dp)
                .testTag("settings_search_empty")
        )
        return
    }
    results.forEach { result ->
        HorizontalDivider(thickness = 1.dp)
        SettingsNavRow(
            page = result.page,
            onClick = { onOpenResult(result) },
            modifier = Modifier.testTag(result.page.testTag),
            title = result.label(text)
        )
    }
}

/** The anchor the tour spotlights for this row, when it points at one at all. */
@Composable
private fun SettingsPage.tourAnchorModifier(): Modifier = when (this) {
    SettingsPage.PERSONAL_INFO -> Modifier.tourAnchor(TourAnchor.SETTINGS_PERSONAL_INFO)
    SettingsPage.AI_CONFIG -> Modifier.tourAnchor(TourAnchor.SETTINGS_AI_CONFIG)
    SettingsPage.PERMISSIONS -> Modifier.tourAnchor(TourAnchor.SETTINGS_PERMISSIONS)
    else -> Modifier
}

/** Re-entry into the guided setup, shaped like the rows around it. */
@Composable
private fun FeatureTourRow(onClick: () -> Unit) {
    SettingsLinkRow(
        icon = Icons.Outlined.Explore,
        title = stringResource(R.string.settings_feature_tour),
        summary = stringResource(R.string.settings_feature_tour_summary),
        onClick = onClick,
        summaryMaxLines = 1,
        horizontalPadding = 16.dp,
        modifier = Modifier.testTag("settings_feature_tour_row")
    )
}

/** In-app feedback entry point, shaped like the rows around it. */
@Composable
private fun FeedbackRow(onClick: () -> Unit) {
    SettingsLinkRow(
        icon = Icons.Outlined.Feedback,
        title = stringResource(R.string.settings_feedback),
        summary = stringResource(R.string.settings_feedback_summary),
        onClick = onClick,
        summaryMaxLines = 1,
        horizontalPadding = 16.dp,
        modifier = Modifier.testTag("settings_feedback_row")
    )
}
