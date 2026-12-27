package com.gotcha.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.gotcha.Channel
import com.gotcha.R
import com.gotcha.agent.ATTACHMENT_PLACEHOLDERS
import com.gotcha.agent.ChatTitle
import com.gotcha.agent.ChatUiState
import com.gotcha.agent.ComposerAttachment
import com.gotcha.agent.ForegroundControlRequest
import com.gotcha.data.FeatureIntroStore
import com.gotcha.data.loadFeatureUsage
import com.gotcha.i18n.stringLookup
import com.gotcha.tools.AgentMode
import com.gotcha.ui.theme.GotchaMono
import com.gotcha.ui.theme.LocalAnimationsEnabled
import com.gotcha.ui.theme.LocalSkin
import com.gotcha.ui.theme.SkinAlertDialog
import com.gotcha.ui.theme.SkinDropdownMenu
import com.gotcha.ui.theme.fade
import com.gotcha.ui.theme.motionSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import androidx.compose.foundation.Image as ComposeImage

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: ChatUiState,
    onSend: (String, List<ComposerAttachment>, Boolean) -> Unit,
    onStop: () -> Unit,
    onConfirm: (Boolean) -> Unit,
    onAnswer: (String?) -> Unit,
    onAnswerForegroundControl: (Boolean) -> Unit = {},
    onOpenDrawer: () -> Unit,
    onOpenSettings: () -> Unit,
    sessionTitle: String? = null,
    onPickFiles: (List<Uri>) -> Unit,
    onRemoveAttachment: (String) -> Unit,
    onSetAttachments: (List<ComposerAttachment>) -> Unit,
    onSwitchAgent: () -> Unit,
    onSetAgent: (AgentMode) -> Unit = {},
    onSetPersona: (Persona?) -> Unit = {},
    onSpeak: (String) -> Unit = {},
    onStopSpeaking: () -> Unit = {},
    onRetrySpeaking: () -> Unit = {},
    onDismissTtsFailure: () -> Unit = {},
    onOpenVoiceSettings: () -> Unit = onOpenSettings,
    onStartListening: () -> Unit = {},
    onStopRecording: () -> Unit = {},
    onRetryVoice: () -> Unit = {},
    onCancelVoice: () -> Unit = {},
    onUsePartialVoice: () -> Unit = {},
    onVoiceTranscriptConsumed: () -> Unit = {},
    onExportChat: () -> Unit = {},
    onBackupChat: () -> Unit = {},
    onOpenChatAssets: () -> Unit = {},
    onReturnToRunning: () -> Unit = {},
    onCreateShareCard: () -> Unit = {},
    onEditMessage: (Long, String, List<ComposerAttachment>) -> Unit = { _, _, _ -> },
    onRevertMessage: (Long) -> Unit = { _ -> },
    onComposerDraftConsumed: () -> Unit = {},
    unreadNotifications: Int = 0,
    onOpenInbox: () -> Unit = {},
    chatKeptOutOfNotifications: Boolean = false,
    onSetChatKeptOutOfNotifications: (Boolean) -> Unit = {},
    protectionsSkipped: Boolean = false,
    onSetProtectionsSkipped: (Boolean) -> Unit = {},
    onDismissUpsell: () -> Unit = {}
) {
    val skin = LocalSkin.current
    val isHome = state.messages.isEmpty()
    // A run is active in a DIFFERENT chat than the one being viewed: sending here
    // is blocked (one agent at a time), and a banner offers a jump back.
    val otherChatRunning = state.runningSessionId != null &&
        state.runningSessionId != state.activeSessionId
    val context = LocalContext.current
    // Introductions to features added after this user's first run. Starts
    // hidden and is filled in by the usage check below, so an already-used
    // feature never flashes as "new".
    val featureIntro = remember { FeatureIntroStore(context) }
    var showMemoryIntro by remember { mutableStateOf(false) }
    var showScheduleIntro by remember { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf("") }
    var inputWasVoice by rememberSaveable { mutableStateOf(false) }
    val pendingAttachments = state.pendingAttachments
    // Id of the user message being edited (composer pre-filled until sent/cancelled).
    var editingMessageId by rememberSaveable { mutableStateOf<Long?>(null) }
    // Id of the user message pending a revert confirmation.
    var pendingRevertId by remember { mutableStateOf<Long?>(null) }
    // Image opened in the full-screen viewer: base64 plus its label.
    var pendingImage by remember { mutableStateOf<ViewedImage?>(null) }
    // "New for you" means new to this user, not merely shipped: a feature they
    // already use never offers its chip, even if they never tapped it. Re-run
    // per empty chat, so using it during this session retires the chip too.
    LaunchedEffect(isHome, state.activeSessionId) {
        if (!isHome) return@LaunchedEffect
        // Blank while the check runs: a chip that was on in the previous empty
        // chat must not flash if the feature has since been used.
        showMemoryIntro = false
        showScheduleIntro = false
        val usage = withContext(Dispatchers.IO) { loadFeatureUsage(context) }
        // Usage retires a chip permanently, so deleting the note or task later
        // does not bring "New for you" back for something they already know.
        if (usage.memory && !featureIntro.hasSeen(FeatureIntroStore.MEMORY)) {
            featureIntro.markSeen(FeatureIntroStore.MEMORY)
        }
        if (usage.schedule && !featureIntro.hasSeen(FeatureIntroStore.SCHEDULE)) {
            featureIntro.markSeen(FeatureIntroStore.SCHEDULE)
        }
        showMemoryIntro = !featureIntro.hasSeen(FeatureIntroStore.MEMORY)
        showScheduleIntro = !featureIntro.hasSeen(FeatureIntroStore.SCHEDULE)
    }
    // A draft handed over by the view model (a tapped daily tip): fill, never send.
    LaunchedEffect(state.composerDraft) {
        state.composerDraft?.let { draft ->
            input = draft
            inputWasVoice = false
            editingMessageId = null
            onComposerDraftConsumed()
        }
    }
    // Dictation can run for many minutes, and Android cuts the microphone when
    // the screen sleeps. Keep it awake while the mic is open; the recording
    // itself is on disk, so even a kill loses nothing already captured.
    val screenView = LocalView.current
    DisposableEffect(state.isRecording || state.isListening) {
        val window = (screenView.context as? android.app.Activity)?.window
        if (state.isRecording || state.isListening) {
            window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose { window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // A transcript handed over by the view model: a finished dictation or a
    // retry of a saved recording. Appended, so typed text is never overwritten.
    LaunchedEffect(state.voiceTranscript) {
        state.voiceTranscript?.let { transcript ->
            input = if (input.isBlank()) transcript else "$input $transcript"
            inputWasVoice = true
            onVoiceTranscriptConsumed()
        }
    }
    val listState = rememberLazyListState()

    // Everything already in the transcript when this chat opened is history, and
    // history should not animate itself in. Re-keyed per session so switching
    // chats does not replay someone else's conversation.
    val arrivalBaseline = remember(state.activeSessionId) {
        state.messages.lastOrNull()?.id ?: -1L
    }
    val animatedIds = remember(state.activeSessionId) { mutableSetOf<Long>() }

    // Picked files are read/parsed off the main thread and queued on the
    // ViewModel (see ChatViewModel.addAttachments); they arrive via state.
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris: List<Uri> ->
        onPickFiles(uris)
    }

    LaunchedEffect(state.messages.size) {
        if (state.messages.isNotEmpty()) {
            delay(100)
            try {
                listState.animateScrollToItem(state.messages.size - 1)
            } catch (_: Exception) {
                listState.scrollToItem(state.messages.size - 1)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                // Transparent so the wallpaper carries the bar on a glass skin.
                // On Deep Space the background underneath is the same colour the
                // bar would have painted, so this changes nothing there.
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color.Transparent
                ),
                title = {
                    Column {
                        Text(
                            if (isHome) {
                                "Gotcha"
                            } else {
                                sessionTitle?.let { ChatTitle.display(it, LocalContext.current.stringLookup()) } ?: "Gotcha"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        // Shown both on the home screen, to confirm a persona
                        // tap actually registered, and once the picker is gone
                        // so the open chat still says which role it's in.
                        val persona = personaById(state.activePersonaId)
                        if (persona != null) {
                            Text(
                                stringResource(persona.name),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("persona_badge")
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.chat_open_menu))
                    }
                },
                actions = {
                    // The inbox bell (issue #100) is the one action on the home
                    // screen. An open chat reaches the inbox from its ⋮ menu
                    // instead, so the bell doesn't crowd the title (issue #110).
                    if (isHome) {
                        InboxButton(unread = unreadNotifications, onClick = onOpenInbox)
                    } else {
                        // Operator can change the device, Monitor cannot. Both
                        // badges name their own mode so that distinction is never
                        // left to icon shape alone.
                        val isOperator = state.activeAgent == AgentMode.OPERATOR
                        val badgeAccent = if (isOperator) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.secondary
                        }
                        Surface(
                            color = if (isOperator) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            contentColor = if (isOperator) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            },
                            shape = RoundedCornerShape(999.dp),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .shadow(
                                    elevation = 8.dp,
                                    shape = RoundedCornerShape(999.dp),
                                    ambientColor = badgeAccent,
                                    spotColor = badgeAccent
                                )
                                .clickable(enabled = !state.isBusy, onClick = onSwitchAgent)
                                .testTag("agent_mode_badge")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    if (isOperator) Icons.Filled.TouchApp else Icons.Outlined.Visibility,
                                    contentDescription = stringResource(
                                        if (isOperator) {
                                            R.string.chat_operator_mode_tap_to_switch
                                        } else {
                                            R.string.chat_monitor_mode_tap_to_switch
                                        }
                                    ),
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    stringResource(if (isOperator) R.string.chat_operator else R.string.chat_monitor),
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        if (state.isSpeaking) {
                            IconButton(onClick = onStopSpeaking) {
                                Icon(
                                    Icons.AutoMirrored.Rounded.VolumeOff,
                                    contentDescription = stringResource(R.string.chat_stop_reading_aloud),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                        ChatOptionsMenu(
                            onExportChat = onExportChat,
                            onBackupChat = onBackupChat,
                            onOpenChatAssets = onOpenChatAssets,
                            onCreateShareCard = onCreateShareCard,
                            shareEnabled = !state.isBusy,
                            keptOutOfNotifications = chatKeptOutOfNotifications,
                            onSetKeptOutOfNotifications = onSetChatKeptOutOfNotifications,
                            protectionsSkipped = protectionsSkipped,
                            onSetProtectionsSkipped = onSetProtectionsSkipped,
                            skipToggleEnabled = !otherChatRunning,
                            unreadNotifications = unreadNotifications,
                            onOpenInbox = onOpenInbox
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (!isHome) {
                ContextMeter(fraction = state.contextUsagePercent)
            }
            // Skip Protections is on for this chat: a loud, always-visible
            // strip with one-tap revoke, so it can never be on unnoticed —
            // including on an empty chat, where there is no transcript yet.
            if (protectionsSkipped) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth().testTag("protections_skipped_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.chat_skip_protections_banner),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { onSetProtectionsSkipped(false) },
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            )
                        ) {
                            Text(stringResource(R.string.chat_skip_protections_turn_off))
                        }
                    }
                }
            }
            if (isHome) {
                // Gender-neutral greetings; the index is saved, so a language change re-reads it.
                val greetings = stringArrayResource(R.array.home_greetings)
                val greetingIndex = rememberSaveable(state.activeSessionId) { greetings.indices.random() }
                val greeting = greetings[greetingIndex.coerceIn(greetings.indices)]
                // `heightIn(min = maxHeight)` inside a scroller keeps the column
                // centred exactly as before whenever it fits, and lets it scroll
                // once it doesn't — which the persona row made reachable on a
                // short screen with the keyboard up.
                BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    val available = maxHeight
                    Column(
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .heightIn(min = available)
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        ComposeImage(
                            // The in-app mark, not the launcher icon: @mipmap/ic_launcher_round
                            // is an adaptive-icon XML, which painterResource cannot load.
                            painter = painterResource(R.drawable.gotcha_logo),
                            contentDescription = stringResource(R.string.chat_gotcha_logo),
                            modifier = Modifier.size(96.dp).clip(CircleShape)
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        Text(
                            greeting,
                            style = MaterialTheme.typography.headlineMedium,
                            textAlign = TextAlign.Center,
                            // The largest text on the home screen, so it takes the
                            // primary ink. Secondary ink over a wallpaper was the
                            // weakest thing on the screen.
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(24.dp))
                        AgentModeSelector(
                            selected = state.activeAgent,
                            onSelect = onSetAgent
                        )
                        // Persona and agent both describe how the chat about to
                        // start will behave, so the picker sits with the selector
                        // rather than with the starters below — and under the same
                        // gate as them: there is nothing to set up a chat for when
                        // the composer can't be used.
                        if (state.isConfigured && !otherChatRunning) {
                            Spacer(modifier = Modifier.height(24.dp))
                            PersonaRow(
                                personas = PERSONAS,
                                selectedId = state.activePersonaId,
                                onPick = onSetPersona
                            )
                        }
                        // The two features a new user most often never finds:
                        // memory and scheduling. Filled, never sent, and each
                        // retires after one tap (see FeatureIntroStore).
                        if (state.isConfigured && !otherChatRunning &&
                            (showMemoryIntro || showScheduleIntro)
                        ) {
                            Spacer(modifier = Modifier.height(24.dp))
                            NewFeatureRow(
                                showMemory = showMemoryIntro,
                                showSchedule = showScheduleIntro,
                                onMemory = {
                                    // Both prompts need a write: memory saves a
                                    // note, scheduling creates a task. Monitor
                                    // would refuse them, so pick the mode the
                                    // chip is asking for; the selector above
                                    // shows the change.
                                    onSetAgent(AgentMode.OPERATOR)
                                    input = context.getString(R.string.starter_remember_this_template)
                                    inputWasVoice = false
                                    featureIntro.markSeen(FeatureIntroStore.MEMORY)
                                    showMemoryIntro = false
                                },
                                onSchedule = {
                                    onSetAgent(AgentMode.OPERATOR)
                                    input = context.getString(R.string.starter_every_morning_template)
                                    inputWasVoice = false
                                    featureIntro.markSeen(FeatureIntroStore.SCHEDULE)
                                    showScheduleIntro = false
                                }
                            )
                        }
                        // Starters are an offer to fill the composer, so they are
                        // only shown when the composer can actually be used: no API
                        // key means typing is disabled, and a run in another chat
                        // blocks sending from here.
                        if (state.isConfigured && !otherChatRunning) {
                            // Re-drawn per session and per persona rather than per
                            // recomposition: picking or switching a persona swaps the
                            // row for its own starters at once, while the three on
                            // offer still don't reshuffle under a rotation.
                            val starterPool = startersFor(personaById(state.activePersonaId))
                            val starters = rememberSaveable(
                                state.activeSessionId,
                                state.activePersonaId,
                                saver = starterPromptLabelsSaver(starterPool)
                            ) {
                                starterPool.shuffled().take(STARTER_PROMPT_COUNT)
                            }
                            if (starters.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(24.dp))
                                StarterPromptRow(
                                    prompts = starters,
                                    onPick = { prompt ->
                                        // Fill, never send: the template is a draft the
                                        // user is expected to edit first.
                                        input = context.getString(prompt.template)
                                        inputWasVoice = false
                                    }
                                )
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("message_list")
                ) {
                    if (state.viewingSample) {
                        item(key = "sample_notice") { SampleChatNotice() }
                    }
                    items(state.messages, key = { it.id }) { message ->
                        // Only what arrives after the chat is open animates, and
                        // each id only ever animates once — `add` is false the
                        // second time an item is composed, which is what stops a
                        // scroll back up from replaying the whole thread.
                        val firstShow = remember(message.id) { animatedIds.add(message.id) }
                        MessageArrival(animate = firstShow && message.id > arrivalBaseline) {
                            MessageBubble(
                                message = message,
                                onSpeak = onSpeak,
                                isSpeaking = state.isSpeaking,
                                onStopSpeaking = onStopSpeaking,
                                onEdit = { target ->
                                    editingMessageId = target.id
                                    // The display placeholders for attachment-only prompts
                                    // leave the composer empty.
                                    input = if (target.text in ATTACHMENT_PLACEHOLDERS) "" else target.text
                                    inputWasVoice = false
                                    onSetAttachments(target.attachments)
                                },
                                onRevert = { target -> pendingRevertId = target.id },
                                onOpenImage = { b64, label, path ->
                                    pendingImage = ViewedImage(b64, label, path)
                                }
                            )
                        }
                    }
                }
            }

            if (state.activity != null) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ActivityPulse(color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        state.activity,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = GotchaMono,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // What the last run ran into that Samosa AI or Pro would answer.
            // The F-Droid build leaves Gotcha Shell out, so a nudge pointing
            // at the Linux shell is never shown there.
            val upsell = state.upsell?.takeIf {
                it.sessionId == state.activeSessionId && !state.isBusy &&
                    (it.reason != com.gotcha.upsell.UpsellReason.SHELL || !Channel.isFdroid)
            }
            if (upsell != null) {
                val openUpsell = LocalUpsell.current
                UpsellCard(
                    audience = upsell.audience,
                    reason = upsell.reason,
                    onOpen = { openUpsell(upsell.reason) },
                    onDismiss = onDismissUpsell,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }

            // Once per run: the user may leave Gotcha while it works (issue #96).
            // From another chat the banner below says so instead.
            if (state.backgroundHint != null && !otherChatRunning) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        state.backgroundHint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Issue #98: that Gotcha is controlling another app, then that it has let go.
            if (state.foregroundControlStatus != null && !otherChatRunning) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        state.foregroundControlStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (state.subAgentRunning != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            MaterialTheme.colorScheme.secondaryContainer,
                            RoundedCornerShape(skin.cornerSmall)
                        )
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.width(16.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "⚡ ${state.subAgentRunning}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                    state.subAgentCurrentAction?.let { action ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            action,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            if (!state.isConfigured) {
                TextButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.chat_set_your_api_key_in))
                }
            }

            // "Agent working in another chat" banner — tap to jump back to it.
            if (otherChatRunning) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(skin.cornerSmall))
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                        .clickable { onReturnToRunning() }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        stringResource(
                            R.string.chat_agent_working_elsewhere,
                            state.runningSessionTitle?.let { ChatTitle.display(it, LocalContext.current.stringLookup()) }
                                ?: stringResource(R.string.chat_another_chat)
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (pendingAttachments.isNotEmpty()) {
                ComposerAttachmentStrip(
                    attachments = pendingAttachments,
                    onRemove = onRemoveAttachment
                )
            }

            if (state.isSpeaking) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                        .clickable { onStopSpeaking() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.AutoMirrored.Rounded.VolumeUp,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.chat_reading_aloud),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.chat_stop),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = stringResource(R.string.chat_stop_speaking),
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }

            // "Editing message" banner above the composer while an edit is armed.
            val editingTarget = editingMessageId?.let { id -> state.messages.firstOrNull { it.id == id } }
            if (editingTarget != null) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    shape = RoundedCornerShape(skin.cornerSmall),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.chat_editing_message_sending_will_rewrite),
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                editingMessageId = null
                                onSetAttachments(emptyList())
                                input = ""
                                inputWasVoice = false
                            }
                        ) {
                            Text(stringResource(R.string.chat_transfer_cancel))
                        }
                    }
                }
            }

            state.ttsFailure?.let { failure ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(skin.cornerSmall),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .testTag("tts_failure_card")
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(
                            stringResource(R.string.tts_error_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(failure.message, style = MaterialTheme.typography.bodySmall)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            if (failure.showSettings) {
                                TextButton(onClick = onOpenVoiceSettings) {
                                    Text(stringResource(R.string.tts_action_voice_settings))
                                }
                            }
                            TextButton(onClick = onDismissTtsFailure) {
                                Text(stringResource(R.string.tts_action_dismiss))
                            }
                            if (failure.canRetry) {
                                TextButton(onClick = onRetrySpeaking) {
                                    Text(stringResource(R.string.tts_action_retry))
                                }
                            }
                        }
                    }
                }
            }

            // Voice failure: sticky above the composer until the user retries
            // or cancels. The recording is still on disk, so nothing here
            // auto-dismisses — a dismissed failure is a lost recording.
            state.voiceFailure?.let { failure ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = RoundedCornerShape(skin.cornerSmall),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .testTag("voice_failure_card")
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(
                            stringResource(R.string.voice_error_title),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(failure.message, style = MaterialTheme.typography.bodySmall)
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            stringResource(
                                when {
                                    failure.canRetry -> R.string.voice_error_kept
                                    failure.requiresReRecord -> R.string.voice_error_nothing_saved
                                    else -> R.string.voice_error_missing_audio
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (failure.partialTranscript.isNotBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                stringResource(R.string.voice_error_partial),
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                stringResource(R.string.voice_partial_quote, failure.partialTranscript),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            if (failure.partialTranscript.isNotBlank()) {
                                TextButton(onClick = onUsePartialVoice) {
                                    Text(stringResource(R.string.voice_use_partial))
                                }
                            }
                            TextButton(onClick = onCancelVoice) {
                                Text(stringResource(R.string.voice_cancel))
                            }
                            TextButton(onClick = onRetryVoice) {
                                Text(
                                    stringResource(
                                        if (failure.canRetry) {
                                            R.string.voice_retry
                                        } else {
                                            R.string.voice_try_again
                                        }
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // One pill rather than a docked row: it floats clear of the bottom
            // edge, and the send button is the only saturated fill on the screen.
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(28.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { filePickerLauncher.launch("*/*") },
                        enabled = !state.isBusy && state.isConfigured && !otherChatRunning &&
                            pendingAttachments.size < ComposerAttachment.MAX_PER_MESSAGE
                    ) {
                        Text("+", style = MaterialTheme.typography.titleLarge)
                    }
                    OutlinedTextField(
                        value = input,
                        onValueChange = {
                            input = it
                            inputWasVoice = false
                        },
                        modifier = Modifier.weight(1f).testTag("chat_input"),
                        shape = RoundedCornerShape(24.dp),
                        placeholder = {
                            Text(
                                stringResource(
                                    when {
                                        state.isTranscribing -> R.string.chat_transcribing
                                        otherChatRunning -> R.string.chat_finish_the_running_chat_first
                                        else -> R.string.chat_let_s_go
                                    }
                                )
                            )
                        },
                        enabled = !state.isBusy && !state.isTranscribing && state.isConfigured && !otherChatRunning,
                        maxLines = 6,
                        singleLine = false,
                        // The pill is the container now; a second outline inside it
                        // reads as a box in a box.
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                            disabledBorderColor = Color.Transparent,
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            disabledContainerColor = Color.Transparent
                        )
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    // All action buttons use the same 40dp box so the layout never resizes
                    val actionMode = composerActionMode(
                        state = state,
                        input = input,
                        hasAttachments = pendingAttachments.isNotEmpty(),
                        isEditing = editingMessageId != null
                    )
                    Box(modifier = Modifier.size(40.dp)) {
                        when (actionMode) {
                            ComposerActionMode.STOP_AGENT -> {
                                Button(
                                    onClick = onStop,
                                    modifier = Modifier.size(40.dp),
                                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                                    shape = CircleShape
                                ) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = stringResource(R.string.chat_stop),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            ComposerActionMode.STOP_RECORDING -> {
                                // Recording in progress — show red stop button for both providers
                                Button(
                                    onClick = onStopRecording,
                                    modifier = Modifier.size(40.dp),
                                    contentPadding = ButtonDefaults.TextButtonContentPadding,
                                    shape = CircleShape,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error
                                    )
                                ) {
                                    Icon(
                                        Icons.Default.Stop,
                                        contentDescription = stringResource(R.string.chat_stop_recording),
                                        modifier = Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onError
                                    )
                                }
                            }
                            ComposerActionMode.TRANSCRIBING -> {
                                // Recording has stopped (or Retry is running) and STT hasn't
                                // returned text yet — animate the mic slot so the user sees
                                // active work and cannot trigger a duplicate recording.
                                TranscribingMicIndicator()
                            }
                            ComposerActionMode.MIC -> {
                                IconButton(
                                    onClick = onStartListening,
                                    modifier = Modifier.size(40.dp),
                                    enabled = state.isConfigured && !otherChatRunning
                                ) {
                                    Icon(
                                        Icons.Default.Mic,
                                        contentDescription = stringResource(R.string.chat_voice_input)
                                    )
                                }
                            }
                            ComposerActionMode.SEND -> {
                                IconButton(
                                    onClick = {
                                        val editTarget = editingMessageId
                                        if (editTarget != null) {
                                            onEditMessage(editTarget, input, pendingAttachments)
                                        } else {
                                            onSend(input, pendingAttachments, inputWasVoice)
                                        }
                                        editingMessageId = null
                                        input = ""
                                        inputWasVoice = false
                                        onSetAttachments(emptyList())
                                    },
                                    modifier = Modifier.size(40.dp).testTag("send_button"),
                                    enabled = state.isConfigured && !otherChatRunning &&
                                        (input.isNotBlank() || pendingAttachments.isNotEmpty())
                                ) {
                                    Icon(
                                        Icons.AutoMirrored.Filled.Send,
                                        contentDescription = stringResource(R.string.chat_send)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.pendingConfirmation?.let { pending ->
        SkinAlertDialog(
            onDismissRequest = { onConfirm(false) },
            title = { Text(stringResource(R.string.chat_allow_these_actions)) },
            text = {
                Text(
                    stringResource(R.string.chat_wants_to_run, pending.description),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(onClick = { onConfirm(true) }) { Text(stringResource(R.string.chat_allow)) }
            },
            dismissButton = {
                TextButton(onClick = { onConfirm(false) }) { Text(stringResource(R.string.chat_deny)) }
            }
        )
    }

    state.pendingForegroundControl?.let { pending ->
        SkinAlertDialog(
            onDismissRequest = { onAnswerForegroundControl(false) },
            title = { Text(pending.title(LocalContext.current.stringLookup())) },
            text = {
                Text(
                    pending.promptText(LocalContext.current.stringLookup()),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(onClick = { onAnswerForegroundControl(true) }) {
                    Text(stringResource(ForegroundControlRequest.ALLOW_LABEL))
                }
            },
            dismissButton = {
                TextButton(onClick = { onAnswerForegroundControl(false) }) {
                    Text(stringResource(ForegroundControlRequest.DENY_LABEL))
                }
            }
        )
    }

    state.pendingQuestion?.let { pending ->
        QuestionDialog(pending = pending, onAnswer = onAnswer)
    }

    // Full-screen image viewer, shown above the chat rather than as a separate
    // navigation destination: closing it must land back on the same scroll
    // position and run.
    pendingImage?.let { image ->
        ImageViewerScreen(
            imageBase64 = image.base64,
            name = image.name.ifBlank { "image.png" },
            sourcePath = image.path,
            onClose = { pendingImage = null }
        )
    }

    val pendingRevert = pendingRevertId?.let { id -> state.messages.firstOrNull { it.id == id } }
    if (pendingRevert != null) {
        SkinAlertDialog(
            onDismissRequest = { pendingRevertId = null },
            title = { Text(stringResource(R.string.chat_revert_to_this_message)) },
            text = {
                Text(
                    stringResource(R.string.chat_this_will_delete_all_messages),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val id = pendingRevert.id
                        pendingRevertId = null
                        onRevertMessage(id)
                    }
                ) { Text(stringResource(R.string.chat_revert)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRevertId = null }) { Text(stringResource(R.string.chat_transfer_cancel)) }
            }
        )
    }
}

/**
 * The inbox bell (issue #100). It fills in while something is unread and wears
 * a badge in the brand colour, not the default error red (issue #110): a dot
 * for one notification, the count from two up.
 */
@Composable
private fun InboxButton(unread: Int, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.testTag("inbox_button")) {
        BadgedBox(
            badge = {
                if (unread > 0) {
                    UnreadBadge(
                        count = unread,
                        showCount = unread > 1,
                        modifier = Modifier.offset(x = (-4).dp, y = 2.dp)
                    )
                }
            }
        ) {
            Icon(
                if (unread > 0) Icons.Filled.Notifications else Icons.Outlined.Notifications,
                contentDescription = if (unread > 0) {
                    pluralStringResource(R.plurals.chat_notifications_unread, unread, unread)
                } else {
                    stringResource(R.string.chat_notifications)
                },
                tint = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

/**
 * The unread marker shared by the inbox bell and the chat menu: the count
 * (capped at 9+), or a plain dot where [showCount] says the count isn't wanted.
 */
@Composable
private fun UnreadBadge(count: Int, showCount: Boolean, modifier: Modifier = Modifier) {
    Badge(
        containerColor = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        modifier = modifier
    ) {
        if (showCount) Text(if (count > 9) "9+" else count.toString())
    }
}

/**
 * The open chat's menu: the markdown chat export, the full backup a chat can be
 * imported back from (issue #83), the "Create share card"
 * (whole-chat aggregation) entry point for the marketing poster, plus whether
 * Gotcha's notifications may use this chat (issue #100). It is also the way to
 * the inbox from an open chat, with a dot on ⋮ while something is unread
 * (issue #110).
 */
@Composable
private fun ChatOptionsMenu(
    onExportChat: () -> Unit,
    onBackupChat: () -> Unit,
    onOpenChatAssets: () -> Unit,
    onCreateShareCard: () -> Unit,
    shareEnabled: Boolean,
    keptOutOfNotifications: Boolean,
    onSetKeptOutOfNotifications: (Boolean) -> Unit,
    protectionsSkipped: Boolean,
    onSetProtectionsSkipped: (Boolean) -> Unit,
    skipToggleEnabled: Boolean,
    unreadNotifications: Int,
    onOpenInbox: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    // Danger dialog for turning the skip on; turning it off applies at once.
    var showSkipDanger by rememberSaveable { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }, modifier = Modifier.testTag("chat_options")) {
            BadgedBox(
                badge = {
                    if (unreadNotifications > 0) {
                        UnreadBadge(
                            count = unreadNotifications,
                            showCount = false,
                            modifier = Modifier.offset(x = (-2).dp, y = 2.dp)
                        )
                    }
                }
            ) {
                Icon(
                    Icons.Default.MoreVert,
                    contentDescription = if (unreadNotifications > 0) {
                        pluralStringResource(R.plurals.chat_options_unread, unreadNotifications, unreadNotifications)
                    } else {
                        stringResource(R.string.chat_options)
                    }
                )
            }
        }
        SkinDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_notifications)) },
                leadingIcon = {
                    Icon(
                        if (unreadNotifications > 0) Icons.Filled.Notifications else Icons.Outlined.Notifications,
                        contentDescription = null
                    )
                },
                trailingIcon = {
                    if (unreadNotifications > 0) UnreadBadge(count = unreadNotifications, showCount = true)
                },
                onClick = {
                    expanded = false
                    onOpenInbox()
                },
                modifier = Modifier.testTag("chat_open_inbox")
            )
            HorizontalDivider()
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_export_chat)) },
                enabled = shareEnabled,
                onClick = {
                    expanded = false
                    onExportChat()
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_back_up_chat)) },
                enabled = shareEnabled,
                onClick = {
                    expanded = false
                    onBackupChat()
                },
                modifier = Modifier.testTag("chat_backup")
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_assets)) },
                onClick = {
                    expanded = false
                    onOpenChatAssets()
                },
                modifier = Modifier.testTag("chat_assets")
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_create_share_card)) },
                enabled = shareEnabled,
                onClick = {
                    expanded = false
                    onCreateShareCard()
                }
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_keep_out_of_notifications)) },
                trailingIcon = { Checkbox(checked = keptOutOfNotifications, onCheckedChange = null) },
                onClick = { onSetKeptOutOfNotifications(!keptOutOfNotifications) },
                modifier = Modifier.testTag("chat_keep_out_of_notifications")
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.chat_skip_protections)) },
                trailingIcon = { Checkbox(checked = protectionsSkipped, onCheckedChange = null) },
                // While another chat runs, the engine is bound elsewhere: the
                // toggle would be a no-op (or read stale), so it is off-limits.
                enabled = skipToggleEnabled,
                onClick = {
                    if (protectionsSkipped) {
                        expanded = false
                        onSetProtectionsSkipped(false)
                    } else {
                        expanded = false
                        showSkipDanger = true
                    }
                },
                modifier = Modifier.testTag("chat_skip_protections")
            )
        }
    }
    if (showSkipDanger) {
        SkinAlertDialog(
            onDismissRequest = { showSkipDanger = false },
            title = { Text(stringResource(R.string.chat_skip_protections_danger_title)) },
            text = {
                Text(
                    stringResource(R.string.chat_skip_protections_danger_text),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showSkipDanger = false
                        onSetProtectionsSkipped(true)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) { Text(stringResource(R.string.chat_skip_protections_turn_on)) }
            },
            dismissButton = {
                TextButton(onClick = { showSkipDanger = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

/**
 * Home-screen segmented control to choose the agent before the first message.
 * Monitor = read-only, Operator = full device control.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentModeSelector(
    selected: AgentMode,
    onSelect: (AgentMode) -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            stringResource(R.string.chat_agent),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            AgentModeOption(
                label = stringResource(R.string.chat_monitor),
                icon = Icons.Outlined.Visibility,
                selected = selected == AgentMode.MONITOR,
                onClick = { onSelect(AgentMode.MONITOR) },
                modifier = Modifier.weight(1f)
            )
            AgentModeOption(
                label = stringResource(R.string.chat_operator),
                icon = Icons.Filled.TouchApp,
                selected = selected == AgentMode.OPERATOR,
                onClick = { onSelect(AgentMode.OPERATOR) },
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            stringResource(
                if (selected == AgentMode.MONITOR) {
                    R.string.chat_read_only_observes_but_cannot
                } else {
                    R.string.chat_full_control_can_make_changes
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/**
 * One half of [AgentModeSelector].
 *
 * Material's own FilterChip marks the chosen one with `secondaryContainer`,
 * which every glass skin leaves translucent — on those the two chips came out
 * the same weight and neither read as chosen. So the difference is carried four
 * ways at once instead of by fill alone: an opaque accent fill, an accent
 * outline, bold label, and a soft accent glow underneath. The unchosen one goes
 * the other way — no fill, hairline outline, dimmed ink — so at a glance the
 * pair reads as one lit and one dark, in every skin.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AgentModeOption(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val colorSpec = motionSpec<Color>(180)
    // A veil of the accent over its own container: the light skins' containers
    // are a few points off their near-white ground, and a fill that pale reads
    // as no fill at all next to the empty one.
    val filled = scheme.primary.copy(alpha = 0.16f).compositeOver(scheme.primaryContainer)
    val container by animateColorAsState(
        targetValue = if (selected) filled else Color.Transparent,
        animationSpec = colorSpec,
        label = "agentModeContainer"
    )
    val content by animateColorAsState(
        targetValue = if (selected) {
            scheme.onPrimaryContainer
        } else {
            scheme.onSurfaceVariant.copy(alpha = 0.75f)
        },
        animationSpec = colorSpec,
        label = "agentModeContent"
    )
    val outline by animateColorAsState(
        targetValue = if (selected) scheme.primary else scheme.outlineVariant.copy(alpha = 0.6f),
        animationSpec = colorSpec,
        label = "agentModeOutline"
    )
    // The glow. Coloured shadow, so it picks up whichever accent the skin uses.
    val glow by animateDpAsState(
        targetValue = if (selected) 10.dp else 0.dp,
        animationSpec = motionSpec(180),
        label = "agentModeGlow"
    )

    Surface(
        selected = selected,
        onClick = onClick,
        shape = CircleShape,
        color = container,
        contentColor = content,
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, outline),
        modifier = modifier.shadow(
            elevation = glow,
            shape = CircleShape,
            ambientColor = scheme.primary,
            spotColor = scheme.primary
        )
    ) {
        Row(
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            )
        }
    }
}

/**
 * Sits above the first bubble of a chat seeded on first run. The transcript is
 * written in the user's voice, so without this line it would read as something
 * they said and Gotcha did — the notice is what keeps a demonstration from
 * passing itself off as history.
 */
@Composable
private fun SampleChatNotice() {
    Surface(
        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("sample_chat_notice")
    ) {
        Text(
            stringResource(R.string.chat_sample_chat_this_one_ships),
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
        )
    }
}

internal enum class ComposerActionMode {
    STOP_AGENT,
    STOP_RECORDING,
    TRANSCRIBING,
    MIC,
    SEND
}

internal fun composerActionMode(
    state: ChatUiState,
    input: String,
    hasAttachments: Boolean,
    isEditing: Boolean
): ComposerActionMode = when {
    state.isBusy -> ComposerActionMode.STOP_AGENT
    state.isRecording || state.isListening -> ComposerActionMode.STOP_RECORDING
    state.isTranscribing -> ComposerActionMode.TRANSCRIBING
    input.isBlank() && !hasAttachments && !isEditing -> ComposerActionMode.MIC
    else -> ComposerActionMode.SEND
}

/**
 * Busy microphone slot shown while dictation is finalizing, uploading, or
 * retrying. Uses the theme's opaque `primaryContainer`/`onPrimaryContainer`
 * pair so contrast holds on every skin, and skips infinite transitions when
 * [LocalAnimationsEnabled] is false (reduced motion, previews, and tests).
 */
@Composable
internal fun TranscribingMicIndicator(modifier: Modifier = Modifier) {
    val animationsEnabled = LocalAnimationsEnabled.current
    val containerColor = MaterialTheme.colorScheme.primaryContainer
    val contentColor = MaterialTheme.colorScheme.onPrimaryContainer
    val trackColor = contentColor.fade(0.22f)
    val voiceInputLabel = stringResource(R.string.chat_voice_input)
    val transcribingLabel = stringResource(R.string.chat_transcribing)

    val rotationDeg: Float
    val pulse: Float
    if (animationsEnabled) {
        val transition = rememberInfiniteTransition(label = "voice_transcribing")
        rotationDeg = transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1100, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "voice_transcribing_rotation"
        ).value
        pulse = transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 700),
                repeatMode = RepeatMode.Reverse
            ),
            label = "voice_transcribing_pulse"
        ).value
    } else {
        rotationDeg = -90f
        pulse = 0.5f
    }

    val haloScale = if (animationsEnabled) 0.88f + 0.12f * pulse else 0.94f
    val haloAlpha = if (animationsEnabled) 0.25f + 0.25f * pulse else 0.30f
    val iconScale = if (animationsEnabled) 0.90f + 0.14f * pulse else 1f
    val iconAlpha = if (animationsEnabled) 0.72f + 0.28f * pulse else 1f

    Box(
        modifier = modifier
            .size(40.dp)
            .testTag("voice_transcribing_indicator")
            .semantics(mergeDescendants = true) {
                contentDescription = voiceInputLabel
                stateDescription = transcribingLabel
                progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
                liveRegion = LiveRegionMode.Polite
                disabled()
            },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .graphicsLayer {
                    scaleX = haloScale
                    scaleY = haloScale
                    alpha = haloAlpha
                }
                .background(containerColor, CircleShape)
        )
        Box(
            modifier = Modifier
                .size(34.dp)
                .background(containerColor, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokePx = 2.5.dp.toPx()
                val diameter = size.minDimension - strokePx
                val topLeft = Offset((size.width - diameter) / 2f, (size.height - diameter) / 2f)
                val arcSize = Size(diameter, diameter)
                val stroke = Stroke(width = strokePx, cap = StrokeCap.Round)
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = stroke
                )
                drawArc(
                    color = contentColor,
                    startAngle = rotationDeg,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = stroke
                )
            }
            Icon(
                imageVector = Icons.Default.Mic,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier
                    .size(18.dp)
                    .graphicsLayer {
                        scaleX = iconScale
                        scaleY = iconScale
                        alpha = iconAlpha
                    }
            )
        }
    }
}
