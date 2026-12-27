package com.gotcha.ui

import android.content.Intent
import android.net.Uri
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.BubbleChart
import androidx.compose.material.icons.outlined.Business
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeveloperMode
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PrivacyTip
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.gotcha.BuildConfig
import com.gotcha.Channel
import com.gotcha.DocumentBlock
import com.gotcha.R
import com.gotcha.auth.ReferralClipboardHelper
import com.gotcha.auth.SamosaDashboard
import com.gotcha.auth.SamosaTier
import com.gotcha.auth.SamosaUser
import com.gotcha.i18n.StringLookup
import com.gotcha.ui.theme.fade
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.text.NumberFormat
import java.time.Duration
import java.time.Instant
import kotlin.math.round

/**
 * Building blocks shared by the settings pages (see [SettingsScreen]). Each page
 * is its own composable in its own file; anything more than one of them needs
 * lives here.
 */

/** The headed sections of the settings home list, in the order they appear. */
enum class SettingsGroup(@StringRes val title: Int) {
    ASSISTANT(R.string.settings_group_assistant),
    AUTOMATION(R.string.settings_group_automation),
    APP(R.string.settings_group_app),
    PRIVACY(R.string.settings_group_privacy),
    HELP(R.string.settings_group_help)
}

/**
 * A settings sub-page, reached from the settings home list and left with Back —
 * the same shape as the system Settings app. `null` in [SettingsScreen]'s page
 * state means the home list itself.
 *
 * [title] doubles as the row label on the home list and the sub-page's top-bar
 * title, so the two can't drift apart.
 *
 * Every settings page. Declaration order is the order within each [SettingsGroup]
 * on the home list; nothing reads the ordinal, so this is the only place the menu
 * is arranged.
 *
 * The home list is grouped rather than one long column: what the assistant thinks
 * with and knows about you, what it does by itself, how the app looks and talks
 * to you, what it may touch, then help. Seventeen ungrouped rows of equal weight
 * made every setting a scroll and a guess.
 *
 * Most pages hang directly off the home list. The exceptions declare a parent:
 * they are full pages, routed and titled like any other, but reached from inside
 * that parent instead of from the home list. Three hubs exist:
 * [SKILLS_AND_CONNECTORS], which puts the accounts the assistant can reach beside
 * the skills that tell it how to use them, [SHELL], which collects the two ways
 * it can run Linux commands, and [ABOUT], which collects "who made this app and
 * what did I agree to".
 */
enum class SettingsPage(
    @StringRes val title: Int,
    @StringRes val summary: Int,
    val testTag: String,
    /** The row's icon, on the home list and in hubs. */
    val icon: ImageVector,
    /** The home-list section this page sits in; null for a page inside a hub. */
    val group: SettingsGroup?,
    /**
     * The page this one is reached from, or null for the home list. Doubles as
     * the Back target, so a nested page returns to its hub rather than skipping
     * out to the home list. Declared lazily because an enum entry cannot name a
     * later one in its own constructor call.
     */
    val parentPage: () -> SettingsPage? = { null }
) {
    AI_CONFIG(
        R.string.settings_page_ai_config,
        R.string.settings_page_ai_config_summary,
        "settings_ai_config_row",
        Icons.Outlined.Psychology,
        SettingsGroup.ASSISTANT
    ),
    SPEECH(
        R.string.settings_page_speech,
        R.string.settings_page_speech_summary,
        "settings_speech_row",
        Icons.Outlined.RecordVoiceOver,
        SettingsGroup.ASSISTANT
    ),
    PERSONAL_INFO(
        R.string.settings_page_personal_info,
        R.string.settings_page_personal_info_summary,
        "settings_personal_info_row",
        Icons.Outlined.Person,
        SettingsGroup.ASSISTANT
    ),
    SKILLS_AND_CONNECTORS(
        R.string.settings_page_skills_and_connectors,
        R.string.settings_page_skills_and_connectors_summary,
        "settings_skills_and_connectors_row",
        Icons.Outlined.Hub,
        SettingsGroup.ASSISTANT
    ),
    SKILLS(
        R.string.settings_page_skills,
        R.string.settings_page_skills_summary,
        "settings_skills_row",
        Icons.Outlined.Extension,
        null,
        { SKILLS_AND_CONNECTORS }
    ),
    PROACTIVE(
        R.string.settings_page_proactive,
        R.string.settings_page_proactive_summary,
        "settings_proactive_row",
        Icons.Outlined.AutoAwesome,
        SettingsGroup.AUTOMATION
    ),
    SCHEDULED_TASKS(
        R.string.settings_page_scheduled_tasks,
        R.string.settings_page_scheduled_tasks_summary,
        "settings_scheduled_tasks_row",
        Icons.Outlined.Schedule,
        SettingsGroup.AUTOMATION
    ),
    ASSISTIVE_BALL(
        R.string.settings_page_assistive_ball,
        R.string.settings_page_assistive_ball_summary,
        "settings_assistive_ball_row",
        Icons.Outlined.BubbleChart,
        SettingsGroup.AUTOMATION
    ),
    SHELL(
        R.string.settings_page_shell,
        R.string.settings_page_shell_summary,
        "settings_shell_row",
        Icons.Outlined.Terminal,
        SettingsGroup.AUTOMATION
    ),
    LINUX_SHELL(
        R.string.settings_page_linux_shell,
        R.string.settings_page_linux_shell_summary,
        "settings_linux_shell_row",
        Icons.Outlined.Terminal,
        null,
        { SHELL }
    ),
    LINUX_TERMINAL(
        R.string.settings_page_linux_terminal,
        R.string.settings_page_linux_terminal_summary,
        "settings_linux_terminal_row",
        Icons.Outlined.Code,
        null,
        { LINUX_SHELL }
    ),
    TERMUX(
        R.string.settings_page_termux,
        R.string.settings_page_termux_summary,
        "settings_termux_row",
        Icons.Outlined.DeveloperMode,
        null,
        { SHELL }
    ),
    APPEARANCE(
        R.string.settings_page_appearance,
        R.string.settings_page_appearance_summary,
        "settings_appearance_row",
        Icons.Outlined.Palette,
        SettingsGroup.APP
    ),
    LANGUAGE(
        R.string.settings_page_language,
        R.string.settings_page_language_summary,
        "settings_language_row",
        Icons.Outlined.Language,
        SettingsGroup.APP
    ),
    NOTIFICATIONS(
        R.string.settings_page_notifications,
        R.string.settings_page_notifications_summary,
        "settings_notifications_row",
        Icons.Outlined.Notifications,
        SettingsGroup.APP
    ),
    CHATS(
        R.string.settings_page_chats,
        R.string.settings_page_chats_summary,
        "settings_chats_row",
        Icons.Outlined.Forum,
        SettingsGroup.APP
    ),
    PERMISSIONS(
        R.string.settings_page_permissions,
        R.string.settings_page_permissions_summary,
        "settings_permissions_row",
        Icons.Outlined.AdminPanelSettings,
        SettingsGroup.PRIVACY
    ),
    PRIVACY(
        R.string.settings_page_privacy,
        R.string.settings_page_privacy_summary,
        "settings_privacy_row",
        Icons.Outlined.PrivacyTip,
        SettingsGroup.PRIVACY
    ),
    ABOUT(
        R.string.settings_page_about,
        R.string.settings_page_about_summary,
        "settings_about_row",
        Icons.Outlined.Info,
        SettingsGroup.HELP
    ),
    ABOUT_SAMOSA(
        R.string.settings_page_about_samosa,
        R.string.settings_page_about_samosa_summary,
        "settings_about_samosa_row",
        Icons.Outlined.Business,
        null,
        { ABOUT }
    ),
    LEGAL(
        R.string.settings_page_legal,
        R.string.settings_page_legal_summary,
        "settings_legal_row",
        Icons.Outlined.Gavel,
        null,
        { ABOUT }
    );

    companion object {
        /** Pages the home list shows: everything that isn't nested inside a hub. */
        val topLevel: List<SettingsPage> get() = entries.filter { it.parentPage() == null }
    }
}

/**
 * A transient message shown as a centred overlay on top of the settings content.
 * [sticky] messages stay until replaced (used while an operation is still running).
 */
data class SettingsOverlay(val text: String, val sticky: Boolean = false)

/** How long a non-sticky overlay message stays on screen. */
private const val OVERLAY_DURATION_MS = 2500L

/**
 * Owns the current overlay message and its auto-dismiss timer, so a page can
 * report progress and results without repeating the timer wiring.
 */
@Stable
class SettingsOverlayState {
    var current by mutableStateOf<SettingsOverlay?>(null)
        private set

    /** Show [text]; a [sticky] message stays until another one replaces it. */
    fun show(text: String, sticky: Boolean = false) {
        // A fresh instance every time, so repeating the same text restarts the timer.
        current = SettingsOverlay(text, sticky)
    }

    internal fun clear() {
        current = null
    }
}

@Composable
fun rememberSettingsOverlayState(): SettingsOverlayState {
    val state = remember { SettingsOverlayState() }
    LaunchedEffect(state.current) {
        state.current?.let {
            if (!it.sticky) {
                delay(OVERLAY_DURATION_MS)
                state.clear()
            }
        }
    }
    return state
}

/**
 * The frame every settings page shares: a titled top bar with a back action, a
 * scrolling content column, and the overlay anchored on top of it.
 *
 * [header] is the one thing that sits outside the scrolling column, pinned
 * between the top bar and the content — the settings home list puts its search
 * field there so it stays reachable however far the list has scrolled.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScaffold(
    title: String,
    onBack: () -> Unit,
    overlay: SettingsOverlayState,
    scrollState: ScrollState = rememberScrollState(),
    header: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Scaffold(
        topBar = {
            TopAppBar(
                // See ChatScreen: glass on a skin that has a wallpaper, and
                // indistinguishable from the default on one that doesn't.
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent
                ),
                title = { Text(title) },
                navigationIcon = {
                    TextButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("settings_back")
                    ) { Text(stringResource(R.string.action_back)) }
                }
            )
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            Column(modifier = Modifier.fillMaxSize()) {
                header?.let {
                    Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) { it() }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(16.dp)
                        .verticalScroll(scrollState),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content
                )
            }

            // Centered rather than bottom-aligned: under the keyboard area BottomCenter
            // reads as a stray toast instead of feedback attached to the field that
            // triggered the test (PR #60 review).
            OverlayMessage(message = overlay.current, modifier = Modifier.align(Alignment.Center))
        }
    }
}

/**
 * Non-interactive toast-style overlay used for transient feedback
 * (e.g. connection test progress and result). Anchored by the caller.
 */
@Composable
private fun OverlayMessage(message: SettingsOverlay?, modifier: Modifier = Modifier) {
    // Keep the last text around so it stays readable through the fade-out.
    var lastText by remember { mutableStateOf("") }
    message?.let { lastText = it.text }
    AnimatedVisibility(
        visible = message != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            tonalElevation = 6.dp,
            shadowElevation = 6.dp,
            modifier = Modifier
                .padding(horizontal = 24.dp, vertical = 32.dp)
                .testTag("settings_overlay")
        ) {
            Text(
                text = lastText,
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
            )
        }
    }
}

/**
 * The credit figure shown to the user: the raw float scaled by ×1000 and
 * rounded to a whole number, with thousands separators. The raw value is never
 * rendered anywhere — this is the only way the balance reaches the UI.
 */
internal fun formatScaledCredits(credits: Double): String =
    NumberFormat.getIntegerInstance().format(round(credits * 1000).toLong())

/** Parses a hex color safely (e.g. #0d6efd), falling back to grey on error. */
internal fun parseBadgeColor(hex: String): Color = try {
    Color(android.graphics.Color.parseColor(hex))
} catch (_: Exception) {
    Color(0xFF6C757D)
}

/** Whole hours left to claim an invite code, or null once the window has closed. */
internal fun remainingClaimHours(
    createdAt: String?,
    now: Instant = Instant.now()
): Long? {
    if (createdAt.isNullOrBlank()) return null
    return try {
        val instant = Instant.parse(createdAt)
        val elapsedHours = Duration.between(instant, now).toHours()
        val remainingHours = com.gotcha.auth.REFERRAL_CLAIM_WINDOW_HOURS - elapsedHours
        remainingHours.takeIf { it > 0 }
    } catch (_: Exception) {
        null
    }
}

/** Pill badge displaying user tier (e.g. Free, Pro, Premium, Influencer). */
@Composable
fun TierPill(tier: SamosaTier, modifier: Modifier = Modifier) {
    val bgColor = parseBadgeColor(tier.badgeColor)
    Surface(
        color = bgColor,
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
    ) {
        Text(
            text = tier.displayName.ifBlank { stringResource(R.string.samosa_tier_free) },
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
        )
    }
}

/** Chip displaying a user tag (e.g. beta_tester, early_adopter). */
@Composable
fun TagChip(tag: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
    ) {
        Text(
            text = tag,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/** "Refer & Earn" card showing the user's invite code, stats, share action, and late claim fallback. */
@Composable
fun ReferAndEarnCard(
    user: SamosaUser,
    onClaimReferral: ((String) -> Unit)? = null,
    referralBusy: Boolean = false,
    referralError: String? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val referral = user.referral
    val code = referral.code ?: ""
    var claimInput by remember { mutableStateOf("") }

    OutlinedCard(
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.referral_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.referral_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (code.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = stringResource(R.string.referral_your_code),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = code,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    OutlinedButton(
                        onClick = { ReferralClipboardHelper.copyReferralCode(context, code) }
                    ) {
                        Text(stringResource(R.string.referral_copy_code))
                    }
                }

                Button(
                    onClick = {
                        ReferralClipboardHelper.shareReferralLink(
                            context = context,
                            code = code,
                            shareUrl = referral.shareUrl
                        )
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.referral_share_link))
                }

                val earnedCredits = formatScaledCredits(referral.creditsEarned)
                Text(
                    text = pluralStringResource(
                        R.plurals.referral_stats,
                        referral.totalReferred,
                        referral.totalReferred,
                        earnedCredits
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            val referredByCode = referral.referredBy?.displayCode?.ifBlank { null }
            if (referredByCode != null) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.fade(0.5f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.referral_referred_by),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Text(
                            text = referredByCode,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            if (referral.canClaim && referral.referredBy == null && onClaimReferral != null) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    text = stringResource(R.string.referral_enter_code),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold
                )

                val remainingHours = remainingClaimHours(user.createdAt)
                if (remainingHours != null) {
                    Text(
                        text = pluralStringResource(
                            R.plurals.referral_claim_hours_left,
                            remainingHours.toInt(),
                            remainingHours
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = claimInput,
                        onValueChange = { claimInput = it.uppercase().trim() },
                        placeholder = { Text(stringResource(R.string.referral_code_placeholder)) },
                        singleLine = true,
                        enabled = !referralBusy,
                        modifier = Modifier.weight(1f)
                    )

                    Button(
                        onClick = { onClaimReferral(claimInput) },
                        enabled = !referralBusy && claimInput.isNotBlank()
                    ) {
                        if (referralBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Text(stringResource(R.string.referral_apply))
                        }
                    }
                }

                if (!referralError.isNullOrBlank()) {
                    Text(
                        text = referralError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

/**
 * Builds the influencer form URL, pre-filling the "Samosa AI login email" question
 * with [email] when both [formUrl] and [entryId] are configured — that field must
 * match the signed-in account or credits land on the wrong one. Falls back to the
 * bare [formUrl] when either is blank, so pre-fill is opt-in via config.
 */
internal fun buildInfluencerFormUrl(
    formUrl: String,
    entryId: String,
    email: String
): String {
    // trim() first: the URL comes from a hand-edited properties file, and stray
    // whitespace baked into BuildConfig would end up inside the launched URL.
    val base = formUrl.trim().trimEnd('/')
    if (base.isBlank() || entryId.isBlank() || email.isBlank()) return base
    return "$base?usp=pp_url&$entryId=${Uri.encode(email.trim())}"
}

/**
 * Card inviting creators with a sizable following to apply for the influencer program.
 * Renders nothing when [BuildConfig.INFLUENCER_FORM_URL] is blank, so a public checkout
 * without the form URL configured stays inert. Also hidden for users whose tier is
 * already "influencer" — they don't need to be invited to apply.
 */
@Composable
fun InfluencerProgramCard(email: String = "", isInfluencer: Boolean = false, modifier: Modifier = Modifier) {
    val formUrl = BuildConfig.INFLUENCER_FORM_URL
    if (formUrl.isBlank() || isInfluencer) return

    val context = LocalContext.current

    OutlinedCard(
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = stringResource(R.string.influencer_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = stringResource(R.string.influencer_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            OutlinedButton(
                onClick = {
                    val url = buildInfluencerFormUrl(
                        formUrl = formUrl,
                        entryId = BuildConfig.INFLUENCER_ENTRY_EMAIL,
                        email = email
                    )
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.influencer_apply))
            }
        }
    }
}

/**
 * What signing in agrees to. This is the only place the Samosa AIR terms are agreed to, so the
 * full text opens right here as well as on the Legal page.
 */
@Composable
private fun SignInTerms() {
    val context = LocalContext.current
    var airTerms by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { airTerms = readAsset(context, "legal/samosa-air-terms.md") }
    Text(
        text = stringResource(R.string.samosa_sign_in_terms_notice),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("samosa_sign_in_terms_notice")
    )
    DocumentBlock(
        title = stringResource(R.string.legal_consent_section_air_terms),
        body = airTerms,
        loadingLabel = stringResource(R.string.legal_consent_loading)
    )
}

/**
 * Samosa AI sign-in block. The Account screen shows all of it; AI Configuration
 * and Speech pass [modelsOnly] and show just the sign-in, or once signed in,
 * a link to manage models: the account itself is reached from the drawer.
 */
@Composable
fun SamosaAuthSection(
    email: String,
    signedIn: Boolean,
    busy: Boolean,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit = {},
    /** Signed in, show only "Manage your Models": no credits, log out or referral cards. */
    modelsOnly: Boolean = false,
    /** Raw remaining credit; scaled ×1000 for display. Null hides the line. */
    creditsRemaining: Double? = null,
    /** Full user profile containing tier, tags, and referral metadata. */
    user: SamosaUser? = null,
    /** Optional callback to claim an invite code. */
    onClaimReferral: ((String) -> Unit)? = null,
    referralBusy: Boolean = false,
    referralError: String? = null,
    /** Applied to the sign-in button only, so the tour can spotlight it. */
    signInModifier: Modifier = Modifier,
    /**
     * Set when the account website is the main sign-in: shows a secondary
     * "Use Google instead" button that runs this.
     */
    onSignInWithGoogle: (() -> Unit)? = null,
    /** False when the caller already shows [email]; it still pre-fills the influencer form. */
    showEmail: Boolean = true
) {
    // The Google callback is null both when Google is the only sign-in and in
    // the F-Droid build, where the website is the only sign-in: tell them apart.
    val websiteSignIn = onSignInWithGoogle != null || Channel.isFdroid
    val context = LocalContext.current
    val openDashboard: (SamosaDashboard.Section) -> Unit = { section ->
        if (!SamosaDashboard.open(context, section)) {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.samosa_auth_no_browser),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(if (signedIn) R.string.samosa_signed_in else R.string.samosa_not_signed_in),
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium
            )
            if (signedIn && user != null && user.tier.displayName.isNotBlank()) {
                TierPill(tier = user.tier)
            }
        }

        if (signedIn && user != null && user.tags.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                user.tags.forEach { tag ->
                    TagChip(tag = tag)
                }
            }
        }

        if (signedIn && showEmail && email.isNotBlank()) {
            Text(
                text = email,
                style = MaterialTheme.typography.bodyMedium
            )
        }
        if (signedIn && modelsOnly) {
            OutlinedButton(
                onClick = { openDashboard(SamosaDashboard.Section.OVERVIEW) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.samosa_manage_models)) }
            return@Column
        }
        if (signedIn && creditsRemaining != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.samosa_credits_remaining, formatScaledCredits(creditsRemaining)),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { openDashboard(SamosaDashboard.Section.BILLING) }) {
                    Text(stringResource(R.string.samosa_add_credits))
                }
            }
        }
        // A plan without Pro's features: what Pro adds, one tap from the pitch.
        val tier = user?.tier
        if (tier != null &&
            com.gotcha.upsell.Upsell.audience(signedIn, tier.id) == com.gotcha.upsell.UpsellAudience.PRO
        ) {
            val openUpsell = LocalUpsell.current
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("settings_upsell_pro")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                ) {
                    Text(
                        stringResource(
                            if (Channel.isFdroid) {
                                R.string.upsell_settings_plan_no_shell
                            } else {
                                R.string.upsell_settings_plan
                            },
                            tier.displayName.ifBlank { tier.id }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { openUpsell(com.gotcha.upsell.UpsellReason.GENERAL) }) {
                        Text(stringResource(R.string.upsell_pro_see), fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
        if (!signedIn) {
            Text(
                text = stringResource(
                    if (websiteSignIn) R.string.samosa_sign_in_hint_website else R.string.samosa_sign_in_hint
                ),
                style = MaterialTheme.typography.bodySmall
            )
            // Every sign-in button is in this section, so the terms reach all of them.
            SignInTerms()
        }
        if (signedIn) {
            OutlinedButton(
                onClick = { openDashboard(SamosaDashboard.Section.OVERVIEW) },
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(R.string.samosa_manage_account)) }

            OutlinedButton(
                onClick = onSignOut,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text(stringResource(if (busy) R.string.samosa_please_wait else R.string.samosa_log_out)) }

            if (user != null) {
                ReferAndEarnCard(
                    user = user,
                    onClaimReferral = onClaimReferral,
                    referralBusy = referralBusy,
                    referralError = referralError
                )
            }

            InfluencerProgramCard(
                email = email,
                isInfluencer = user?.tier?.id.equals("influencer", ignoreCase = true)
            )
        } else {
            Button(
                onClick = onSignIn,
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .then(signInModifier)
            ) {
                Text(
                    stringResource(
                        when {
                            busy -> R.string.samosa_signing_in
                            websiteSignIn -> R.string.samosa_sign_in_website
                            else -> R.string.samosa_sign_in
                        }
                    )
                )
            }
            if (onSignInWithGoogle != null) {
                TextButton(
                    onClick = onSignInWithGoogle,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.samosa_sign_in_google_instead)) }
            }
        }
    }
}

/**
 * Keeps a Samosa sign-in card current while its screen is open: re-reads the
 * session through [onSessionChanged] when [sessionChanges] fires (a sign-in
 * that finished after a restart, or a session that ended elsewhere), and calls
 * [onResumed] each time the screen comes back, for example from the account
 * website, so credits bought there show up.
 */
@Composable
fun SamosaSessionSync(
    sessionChanges: Flow<Unit>,
    onSessionChanged: () -> Unit,
    onResumed: () -> Unit
) {
    val latestOnSessionChanged by androidx.compose.runtime.rememberUpdatedState(onSessionChanged)
    val latestOnResumed by androidx.compose.runtime.rememberUpdatedState(onResumed)
    LaunchedEffect(sessionChanges) {
        sessionChanges.collect { latestOnSessionChanged() }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        var first = true
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // The first resume is the screen opening; it loads on its own.
                if (first) first = false else latestOnResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/**
 * The field a settings search result asked the open page to point at (#92),
 * and how the page says it has done so. [SettingsScreen] provides it; each
 * field opts in through [settingsField] or [settingsHighlight], so no page
 * needs a parameter for it.
 */
@Stable
class SettingsHighlight(val field: SettingsField?, val onConsumed: () -> Unit) {
    /**
     * Set once the user touches the page. From then on the field is no longer
     * kept in view, so a highlight never fights the user's own scrolling.
     */
    @Volatile
    var userTouched = false
}

val LocalSettingsHighlight = compositionLocalOf { SettingsHighlight(field = null, onConsumed = {}) }

/** Set on a field while a search result is pointing at it — what tests read. */
val SettingsHighlighted = SemanticsPropertyKey<Boolean>("SettingsHighlighted")
var SemanticsPropertyReceiver.settingsHighlighted by SettingsHighlighted

private const val HIGHLIGHT_FADE_MS = 1_500

/**
 * How long a highlighted field is kept in view as the page settles around it.
 * Under the Settings screen's lapse, which ends the highlight regardless.
 */
private const val FOLLOW_MS = 2_500L

private const val HIGHLIGHT_ALPHA = 0.24f
private val HighlightCorner = 8.dp

/**
 * Makes this node a place a settings search can land: when [tag] is the
 * highlighted field, it scrolls into view and wears a tint that fades out, then
 * the highlight is consumed so Back or a rotation can't replay it. Does not tag
 * the node — see [settingsField] for the usual case.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.settingsHighlight(tag: String): Modifier {
    val highlight = LocalSettingsHighlight.current
    val isTarget = highlight.field?.testTag == tag
    val requester = remember { BringIntoViewRequester() }
    val tint = remember { Animatable(0f) }
    // Where the field sits on screen, read only while it is the target.
    var fieldTop by remember { mutableFloatStateOf(Float.NaN) }
    if (isTarget) {
        LaunchedEffect(highlight) {
            tint.snapTo(1f)
            // A frame first, so the field has been laid out — it may sit in a
            // section that opened in this same composition.
            withFrameNanos { }
            requester.bringIntoView()
            var fade = launch { tint.animateTo(0f, tween(HIGHLIGHT_FADE_MS)) }
            // Content above the field can still arrive after the jump (the Samosa
            // account card loads once AI Configuration is open) and push it back
            // off screen. Bring it back and light it again each time it moves,
            // until the user touches the page.
            val follow = launch {
                snapshotFlow { fieldTop }.drop(1).collect {
                    if (highlight.userTouched) return@collect
                    requester.bringIntoView()
                    fade.cancel()
                    fade = launch {
                        tint.snapTo(1f)
                        tint.animateTo(0f, tween(HIGHLIGHT_FADE_MS))
                    }
                }
            }
            delay(FOLLOW_MS)
            follow.cancel()
            fade.join()
            highlight.onConsumed()
        }
    }
    val color = MaterialTheme.colorScheme.primary
    return this
        .bringIntoViewRequester(requester)
        .onGloballyPositioned { if (isTarget) fieldTop = it.positionInRoot().y }
        .semantics { if (isTarget) settingsHighlighted = true }
        .drawBehind {
            if (tint.value > 0f) {
                drawRoundRect(
                    color = color.copy(alpha = HIGHLIGHT_ALPHA * tint.value),
                    cornerRadius = CornerRadius(HighlightCorner.toPx())
                )
            }
        }
}

/** Tags a settings control and makes it a search landing spot, under one name. */
@Composable
fun Modifier.settingsField(tag: String): Modifier = testTag(tag).settingsHighlight(tag)

/**
 * A collapsed-by-default disclosure for the knobs a page has but most people
 * never touch — model overrides, loop limits, timeouts. Keeps them one tap away
 * without letting them crowd out the two or three controls that actually decide
 * whether the app works.
 *
 * Uses the same text triangle as the permission groups rather than an icon font,
 * so the settings pages keep one disclosure idiom.
 *
 * [testTag] tags the header row, which is the part a test clicks to expand.
 * Expansion is remembered per page visit (`rememberSaveable`), so a rotation or
 * a trip to Android Settings doesn't fold the section back up mid-edit. The
 * fields inside stay hoisted in the calling screen, so collapsing the section
 * never discards what was typed into it.
 *
 * A search result pointing at a field inside opens the section on arrival — the
 * field isn't composed while folded, so there would be nothing to scroll to.
 * It starts open rather than animating open, so the scroll lands on where the
 * field will stay, not where it is halfway through the expansion.
 */
@Composable
fun SettingsAdvancedSection(
    testTag: String,
    title: String = stringResource(R.string.settings_advanced),
    content: @Composable ColumnScope.() -> Unit
) {
    val holdsHighlight = LocalSettingsHighlight.current.field?.section == testTag
    var expanded by rememberSaveable { mutableStateOf(holdsHighlight) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded }
            .padding(vertical = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (expanded) "▼ " else "▶ ",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium
        )
    }
    AnimatedVisibility(visible = expanded) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
    }
}

/**
 * A label with a trailing switch — the settings screens' standard boolean row.
 *
 * [switchTestTag] tags the `Switch` rather than the row, so a test that clicks
 * it actually toggles something; a tag on the row would find a node that isn't
 * toggleable and no-op silently. [switchContentDescription] names the `Switch`
 * for the same reason — it is what a UiAutomator/Maestro flow, which cannot see
 * test tags, has to aim at.
 *
 * [switchTestTag] is also the name a settings search result uses for the row;
 * the whole row is what scrolls into view and tints (see [settingsHighlight]).
 *
 * [enabled] disables the `Switch` (greyed out, no tap effect) for a row whose
 * action depends on a prerequisite the user has not met yet; the caller should
 * also explain the prerequisite nearby.
 */
@Composable
fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    isLarge: Boolean = false,
    enabled: Boolean = true,
    switchTestTag: String? = null,
    switchContentDescription: String? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            // The tint covers the label as well as the switch it names.
            .then(if (switchTestTag != null) Modifier.settingsHighlight(switchTestTag) else Modifier),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = if (isLarge) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            modifier = Modifier
                .then(if (switchTestTag != null) Modifier.testTag(switchTestTag) else Modifier)
                .then(
                    if (switchContentDescription != null) {
                        Modifier.semantics { contentDescription = switchContentDescription }
                    } else {
                        Modifier
                    }
                )
        )
    }
}

/** Always produce a human-readable error string for a community-skill import failure. */
fun formatImportError(t: Throwable, text: StringLookup): String {
    val msg = t.message?.takeIf { it.isNotBlank() }
    val causeMsg = t.cause?.message?.takeIf { it.isNotBlank() }
    return when {
        !msg.isNullOrBlank() -> msg
        !causeMsg.isNullOrBlank() -> causeMsg
        else -> t::class.java.simpleName
    }.let { text(R.string.settings_import_failed, it) }
}
