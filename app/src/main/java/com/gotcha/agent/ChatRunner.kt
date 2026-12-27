package com.gotcha.agent

import android.app.Application
import android.app.Notification
import android.os.SystemClock
import com.gotcha.GotchaApp
import com.gotcha.R
import com.gotcha.audio.AudioModel
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.CompletionFeedback
import com.gotcha.audio.TtsApiOverride
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.TtsFailure
import com.gotcha.audio.TtsFailureType
import com.gotcha.audio.TtsFailureUi
import com.gotcha.audio.TtsFailures
import com.gotcha.audio.TtsResult
import com.gotcha.audio.VoiceTestResult
import com.gotcha.data.ChatHistoryRepository
import com.gotcha.data.ChatSession
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.Language
import com.gotcha.i18n.stringLookup
import com.gotcha.llm.ChatMessage
import com.gotcha.llm.DocumentPart
import com.gotcha.llm.LLMClient
import com.gotcha.llm.attachmentsUserMessage
import com.gotcha.notifications.AttentionKind
import com.gotcha.notifications.AttentionNotifier
import com.gotcha.notifications.ChatCompletionNotifier
import com.gotcha.notifications.LocalNotificationStore
import com.gotcha.notifications.NotificationCategory
import com.gotcha.notifications.NotificationTarget
import com.gotcha.notifications.RunOutcome
import com.gotcha.scheduled.ScheduledStart
import com.gotcha.scheduled.ScheduledTask
import com.gotcha.scheduled.ScheduledTaskRuns
import com.gotcha.scheduled.TaskRunStatus
import com.gotcha.service.ChatRunService
import com.gotcha.service.RunningChat
import com.gotcha.tools.AgentMode
import com.gotcha.tools.GotchaSettingsUpdate
import com.gotcha.tools.ScreenPerception
import com.gotcha.tools.ToolResult
import com.gotcha.tools.mergeProfileUpdate
import com.gotcha.ui.ConfirmationOverlay
import com.gotcha.ui.ForegroundControlIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * What the chat screen shows of the session bound to [ChatRunner]'s engine and
 * of the run in progress, if any. [transcript], [activity], the sub-agent
 * fields and [tokenCount] are about [boundSessionId]; the gates and the run
 * fields are shown whichever chat is being viewed.
 */
data class RunState(
    val boundSessionId: String? = null,
    val transcript: List<UiMessage> = emptyList(),
    val isBusy: Boolean = false,
    val runningSessionId: String? = null,
    val runningSessionTitle: String? = null,
    val backgroundHint: String? = null,
    val activity: String? = null,
    val subAgentRunning: String? = null,
    val subAgentCurrentAction: String? = null,
    val pendingConfirmation: PendingConfirmation? = null,
    val pendingForegroundControl: ForegroundControlRequest? = null,
    val foregroundControlStatus: String? = null,
    val pendingQuestion: PendingQuestion? = null,
    val pendingPermission: String? = null,
    val tokenCount: Int = 0,
    val isConfigured: Boolean = false,
    val isSpeaking: Boolean = false,
    /** Sticky inline TTS failure banner, independent of the chat transcript. */
    val ttsFailure: TtsFailureUi? = null,
    /**
     * The chat whose protections are skipped (issue #155), or null. Shown
     * whichever chat is viewed; the banner lights up when it is the open one.
     */
    val protectionsSkippedSessionId: String? = null,
    /** The Samosa AI / Pro nudge the last run brought up, or null. Not saved with the chat. */
    val upsell: ChatUpsell? = null
)

/** A nudge shown under a chat's transcript: in [sessionId], to [audience], because of [reason]. */
data class ChatUpsell(
    val sessionId: String,
    val audience: com.gotcha.upsell.UpsellAudience,
    val reason: com.gotcha.upsell.UpsellReason
)

/** A chat screen following [ChatRunner]. Called on the thread that changed the state. */
interface ChatRunObserver {
    fun onRunStateChanged(old: RunState, new: RunState)

    /** [ChatRunner.settings] was reloaded, by the screen or by the agent itself. */
    fun onSettingsChanged() {}
}

/** The chat the user is looking at when they send: what a run binds the engine to. */
data class ViewedChat(
    val sessionId: String?,
    val messages: List<UiMessage>,
    val agent: AgentMode,
    val personaId: String?
)

/**
 * Owns the chat agent and the run in progress, for as long as the process lives
 * (issue #111). A run used to live in `ChatViewModel.viewModelScope`, so it ended
 * whenever `MainActivity` finished: swiped out of Recents, or Back on the home
 * screen. The runner is held by [GotchaApp]; `ChatViewModel` binds it to the chat
 * being viewed, starts runs on it and follows its [state], and a ViewModel
 * created later picks up the run where it is.
 *
 * Everything that must keep working with no screen lives here: the engine and
 * its transcript, the question/confirmation/permission/foreground-control gates,
 * the keep-alive service, the task-finished and needs-input notifications, and
 * reading a reply aloud.
 */
@Suppress("TooManyFunctions", "LargeClass")
class ChatRunner(private val app: Application) : AgentEvents {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val settingsRepository = SettingsRepository(app)
    val historyRepository = ChatHistoryRepository(app)
    private val confirmationOverlay = ConfirmationOverlay(app)
    private val foregroundControlIndicator = ForegroundControlIndicator(app)
    private val completionNotifier = ChatCompletionNotifier(app)
    private val attentionNotifier = AttentionNotifier(app)
    private val localNotificationStore = LocalNotificationStore(app)
    private val runMarker = RunInProgressMarker(settingsRepository.prefs)

    var settings: Settings = Settings()
        private set
    var client: LLMClient? = null
        private set

    val ttsEngine: TtsEngine = TtsEngine(
        app,
        settings.effectiveTtsBaseUrl,
        settings.effectiveTtsApiKey,
        onUnauthorized = { scope.launch { onSamosaUnauthorized() } }
    )

    /** The TTS models last fetched by the screen; they name the default voice. */
    @Volatile
    var ttsModels: List<AudioModel> = emptyList()

    /** True when the active LLM run was initiated by voice dictation. */
    @Volatile
    private var currentRunIsVoice = false

    /**
     * Set by the Activity in onStart/onStop; drives whether gates notify and use
     * the overlay. Once the Activity is gone its last onStop left this false.
     */
    val appInForeground: Boolean get() = foreground.value
    private val foreground = MutableStateFlow(true)

    /**
     * [foreground] without the onStop of a rotation: a special-access wait reads
     * leaving and coming back as "returned from Settings", which a rotation is not.
     */
    private val shownForAccess = MutableStateFlow(true)

    internal val engine = AgentEngine(
        appContext = app,
        events = this,
        historyRepository = historyRepository,
        settingsProvider = { settings },
        clientProvider = { client },
        onUpdateUserProfile = { update ->
            // Reload so a manual Personal Info edit isn't clobbered by a stale snapshot,
            // then persist and refresh the cached settings the engine reads next turn.
            val merged = mergeProfileUpdate(settingsRepository.load(), update)
                ?: return@AgentEngine ToolResult.ok("No material change — profile left as is.")
            settingsRepository.save(merged.updated)
            settings = merged.updated
            com.gotcha.data.MemoryStore.syncUserFile(merged.updated)
            // Surface the change to the user: the profile is silently re-injected into every
            // future prompt, so a prompt-injected update_user_profile call must not go
            // unnoticed. A TOOL bubble in the transcript gives the user a chance to catch
            // and revert a poisoned update. Dispatched to Main because this handler runs
            // inside the tool executor's IO context while appendTranscript touches UI state.
            withContext(Dispatchers.Main) {
                appendTranscript(
                    MessageKind.TOOL,
                    app.getString(R.string.runner_profile_updated, merged.changedFields.joinToString(", "))
                )
            }
            ToolResult.ok(
                "Updated " + merged.changedFields.joinToString(", ") + ". " +
                    "The new value will be used from the next message."
            )
        },
        onUpdateGotchaSettings = { plan ->
            // Only reached after the user approved this exact change.
            com.gotcha.tools.saveApprovedSettings(app, settingsRepository, plan)
            withContext(Dispatchers.Main) {
                // Rebuilds the cached settings the engine reads next round, and the
                // speech engines; the skin and services follow settingsChangeNotifier.
                refreshSettings()
                appendTranscript(
                    MessageKind.TOOL,
                    "Assistant changed settings: " + plan.lines().joinToString("; ") + "."
                )
            }
            ToolResult.ok(GotchaSettingsUpdate.appliedMessage(plan))
        },
        // Persist the ENGINE session's own data, never the viewed session's —
        // the user may be browsing another chat while this run continues.
        displayMessagesProvider = { _state.value.transcript },
        agentModeProvider = { engineAgent }
    )

    private var confirmationGate: CompletableDeferred<Boolean>? = null
    private var questionGate: CompletableDeferred<String>? = null
    private var permissionGate: CompletableDeferred<Boolean>? = null
    private var foregroundControlGate: CompletableDeferred<Boolean>? = null
    private var agentJob: Job? = null

    /** Next UiMessage id in [RunState.transcript]. */
    private var nextTranscriptId = 0L

    /**
     * The scheduled task whose run is in flight (issue #132), or null for a run
     * the user started. Its outcome goes into the task's history.
     */
    private var scheduledTask: ScheduledTask? = null

    /** Agent mode of the session currently bound to [engine]. */
    internal var engineAgent: AgentMode = AgentMode.MONITOR

    /**
     * True when the run in flight has so far ended on an error bubble (LLM
     * failure, user interruption, …) rather than on a reply. A failed tool call
     * the agent then recovers from is followed by a reply, which clears it, so a
     * blocked web page along the way doesn't turn a finished task into "Failed".
     * Decides whether an arriving reply gets the normal alert or the error buzz,
     * since the engine reports both outcomes through the same `onAssistantReply`
     * path, and whether the task-finished notification says Done or Failed.
     */
    @Volatile
    private var runEndedOnError = false

    private val _state = MutableStateFlow(RunState())
    val state: StateFlow<RunState> = _state.asStateFlow()

    private val observers = CopyOnWriteArrayList<ChatRunObserver>()

    /**
     * Live per-session token counts. Updated on every [onTokenCount] so the
     * drawer's per-row readout doesn't lag one round behind the running
     * session. The persisted [ChatSession.tokenCount] on disk catches up
     * through [AgentEngine.saveCurrentSession], so this overlay is read-first,
     * disk-second.
     */
    private val _liveTokenBySession = MutableStateFlow<Map<String, Int>>(emptyMap())
    val liveTokenBySession: StateFlow<Map<String, Int>> = _liveTokenBySession.asStateFlow()

    /**
     * Special-access markers ("special:*") the Activity should deep-link to.
     * Runtime permissions travel as [RunState.pendingPermission] instead —
     * they need an answer, and this is a fire-and-forget signal. One raised
     * while Gotcha is out of sight is held until it is back in front.
     */
    private val _permissionRequests = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val permissionRequests: SharedFlow<String> = _permissionRequests.asSharedFlow()

    /** A special-access marker waiting for Gotcha to be in front; see [onPermissionRequest]. */
    private val heldSpecialAccess = AtomicReference<Pair<String, Long>?>(null)

    /**
     * Bumped when the runner adds an inbox entry of its own (an interrupted
     * run, issue #105) or marks a chat's entries read (issue #116), so the bell
     * re-reads its unread count: the Activity's read in onResume can come
     * before the change is written.
     */
    private val _inboxChanges = MutableStateFlow(0)
    val inboxChanges: StateFlow<Int> = _inboxChanges.asStateFlow()

    /**
     * Once-per-process startup: the chat-directory migration, the sample
     * seeding and the report of a run that died with the last process. Anything
     * that loads a saved chat before the UI is up (a notification tap) waits for
     * it, or the migration could move the chat out from under the load.
     */
    val startup: Job

    init {
        ScreenPerception.appContext = app
        com.gotcha.agent.skills.SkillRegistry.init(app)
        refreshSettings()
        bindFresh(java.util.UUID.randomUUID().toString(), AgentMode.MONITOR)
        startup = scope.launch {
            migrateChatDirsIfNeeded()
            com.gotcha.data.SampleChatSeeder.seedIfNeeded(historyRepository, settingsRepository.prefs)
            reportInterruptedRun()
        }
        // Stop on the ongoing "Gotcha is working…" notification (issue #105),
        // which works with no Activity at all.
        scope.launch { ChatRunService.stopRequests.collect { stop() } }
    }

    fun addObserver(observer: ChatRunObserver) {
        observers += observer
    }

    fun removeObserver(observer: ChatRunObserver) {
        observers -= observer
    }

    private fun setState(transform: (RunState) -> RunState) {
        val old: RunState
        val new: RunState
        synchronized(_state) {
            old = _state.value
            new = transform(old)
            _state.value = new
        }
        if (old != new) observers.forEach { it.onRunStateChanged(old, new) }
    }

    /** True while a run is in flight, or about to be. */
    val isRunning: Boolean get() = _state.value.let { it.isBusy || it.runningSessionId != null }

    // ---- Binding the engine to a chat (only while idle) ----

    /** Points the engine at a new, empty chat [sessionId]. */
    internal fun bindFresh(sessionId: String, agent: AgentMode) {
        engine.history.clear()
        engine.sessionId = sessionId
        engine.tokenCount = 0
        engine.restoreTitle(null)
        // Without this the previous chat's run summaries survive into the
        // new session: the share card would promote the old conversation
        // and saveCurrentSession() would persist the stale list into the
        // new chat file.
        engine.restoreRunSummaries(emptyList())
        engine.sessionIsSample = false
        // A new chat never inherits the previous one's persona: it is picked
        // per chat, on the home screen this call is about to show.
        engine.sessionPersonaId = null
        engine.setupWorkingDir(create = false)
        engineAgent = agent
        bound(sessionId, emptyList(), 0)
    }

    /** Points the engine at the saved chat [session], shown as [transcript]. */
    internal fun bindSaved(session: ChatSession, agent: AgentMode, transcript: List<UiMessage>) {
        engine.history.clear()
        engine.history.addAll(session.messages)
        engine.sessionId = session.id
        engine.tokenCount = session.tokenCount
        engine.restoreTitle(if (session.isFallbackTitle()) null else session.title)
        engine.restoreRunSummaries(session.runSummaries)
        engine.sessionIsSample = session.isSample
        engine.sessionPersonaId = session.personaId
        engine.setupWorkingDir()
        engineAgent = agent
        bound(session.id, transcript, session.tokenCount)
    }

    private fun bound(sessionId: String, transcript: List<UiMessage>, tokens: Int) {
        nextTranscriptId = nextIdAfter(transcript)
        // A skip belongs to the live binding: rebinding to another chat drops
        // it, but sending again in the same chat (bindForSend reloads it) must
        // not. Keyed off the previous binding, never the id string alone.
        if (protectionsSkippedSessionId != null && _state.value.boundSessionId != sessionId) {
            protectionsSkippedSessionId = null
            engine.revokeSkipProtections()
        }
        setState {
            it.copy(
                boundSessionId = sessionId,
                transcript = transcript,
                tokenCount = tokens,
                activity = null,
                subAgentRunning = null,
                subAgentCurrentAction = null,
                protectionsSkippedSessionId = protectionsSkippedSessionId
            )
        }
    }

    /**
     * Per-chat Skip Protections (issue #155). When [on] and [sessionId] is the
     * bound chat, the engine's in-app approvals are pre-granted until revoked
     * or rebound. In-memory only; default off. Voice calls never call this.
     */
    fun setProtectionsSkipped(sessionId: String, on: Boolean) {
        // Anything for a chat that is not bound is a no-op: without this,
        // touching an idle chat would silently revoke the running chat's skip.
        if (sessionId != _state.value.boundSessionId) return
        if (on) {
            protectionsSkippedSessionId = sessionId
            engine.skipProtections = true
        } else {
            protectionsSkippedSessionId = null
            engine.revokeSkipProtections()
        }
        setState { it.copy(protectionsSkippedSessionId = protectionsSkippedSessionId) }
    }

    /** True when the skip is active for the bound chat. */
    fun isProtectionsSkipped(sessionId: String): Boolean =
        protectionsSkippedSessionId == sessionId && sessionId == _state.value.boundSessionId

    @Volatile
    private var protectionsSkippedSessionId: String? = null

    /**
     * Point [engine] at [view] (the session being viewed) so a run operates on
     * it. Only called while nothing else runs, so re-pointing the engine here
     * is safe. Reloads the session's LLM history from disk when the engine had
     * drifted to another session.
     */
    internal suspend fun bindForSend(view: ViewedChat) {
        val viewedId = view.sessionId
        if (viewedId != null && engine.sessionId != viewedId) {
            val saved = historyRepository.loadSession(viewedId)
            engine.history.clear()
            engine.sessionId = viewedId
            if (saved != null) {
                engine.history.addAll(saved.messages)
                engine.tokenCount = saved.tokenCount
                engine.restoreTitle(if (saved.isFallbackTitle()) null else saved.title)
                engine.restoreRunSummaries(saved.runSummaries)
                engine.sessionIsSample = saved.isSample
            } else {
                engine.tokenCount = 0
                engine.restoreTitle(null)
                engine.restoreRunSummaries(emptyList())
                engine.sessionIsSample = false
            }
            engine.setupWorkingDir()
        }
        engineAgent = view.agent
        engine.sessionPersonaId = view.personaId
        bound(engine.sessionId ?: return, view.messages, engine.tokenCount)
    }

    /**
     * Adds a bubble to the bound chat's transcript: the agent's output, or a
     * notice from the screen while the bound chat is the one being viewed.
     */
    internal fun appendTranscript(
        kind: MessageKind,
        text: String,
        imageBase64: String? = null,
        attachments: List<ComposerAttachment> = emptyList(),
        subAgentSteps: List<String> = emptyList(),
        reasoningContent: String? = null,
        imagePath: String? = null
    ) {
        when (kind) {
            MessageKind.ERROR -> runEndedOnError = true
            MessageKind.ASSISTANT -> runEndedOnError = false
            else -> Unit
        }
        setState {
            val message = UiMessage(
                id = nextTranscriptId++,
                kind = kind,
                text = text,
                imageBase64 = imageBase64,
                subAgentSteps = subAgentSteps,
                subAgentCollapsed = true,
                reasoningContent = reasoningContent,
                attachments = attachments,
                imagePath = imagePath
            )
            it.copy(transcript = it.transcript + message)
        }
    }

    /** Drops [sessionId]'s live token count, e.g. once the chat is deleted. */
    internal fun forgetLiveTokens(sessionId: String) {
        _liveTokenBySession.update { it - sessionId }
    }

    // ---- Runs ----

    /** Sends [text] with [attachments] in [view] and runs the agent on it. */
    internal fun send(view: ViewedChat, text: String, attachments: List<ComposerAttachment>, isVoice: Boolean) {
        // The caller checked isRunning, but a run only shows as busy once
        // executeRun starts, after the viewed chat is loaded from disk. Until then
        // the job itself is the claim, so a second send (a double tap) is refused
        // rather than appended to the same history and run alongside it.
        if (isRunning || agentJob?.isActive == true) return
        currentRunIsVoice = isVoice
        agentJob = scope.launch {
            // Ensure the engine is bound to the session being viewed. After a
            // previous run finished while the user browsed elsewhere, the engine
            // may still point at that older session — reload the viewed one.
            bindForSend(view)
            val msg = buildUserMessage(text, attachments)
            engine.history += msg
            appendTranscript(MessageKind.USER, userDisplayText(text, msg, attachments), attachments = attachments)
            val runningId = engine.sessionId ?: return@launch
            executeRun(engineAgent, runningId)
        }
    }

    /**
     * Starts the run of scheduled [task] (issue #132), with its prompt and
     * [attachments] as the user's message: in a new chat, or at the end of the
     * task's chat in same-chat mode, falling back to a new chat when that one
     * is gone. Never runs alongside another run. The screen is left where it is:
     * it only follows the run when the user is already looking at that chat.
     */
    internal suspend fun startScheduled(task: ScheduledTask, attachments: List<ComposerAttachment>): ScheduledStart {
        startup.join()
        if (isRunning || agentJob?.isActive == true) return ScheduledStart.Busy
        // With no model the engine returns without a word, which would read as "Done".
        // The chat screen can't send then either.
        if (client == null) return ScheduledStart.Failed(app.getString(R.string.scheduled_task_ai_not_set_up))
        val saved = task.chatSessionId?.takeIf { task.sameChat }?.let { historyRepository.loadSession(it) }
        // Loading the chat suspended: a send may have started meanwhile.
        if (isRunning || agentJob?.isActive == true) return ScheduledStart.Busy
        // The alarm may have started the process: with no screen ever shown,
        // nothing has said yet that Gotcha is out of sight.
        if ((app as? GotchaApp)?.hasStartedActivity == false) foreground.value = false
        if (saved != null) {
            // The run uses the task's mode, but the chat keeps its own: a task
            // must not leave the user's chat switched to another mode.
            val chatMode = saved.agentMode?.let { runCatching { AgentMode.valueOf(it) }.getOrNull() } ?: AgentMode.MONITOR
            bindSaved(saved, chatMode, saved.displayMessages)
        } else {
            bindFresh(java.util.UUID.randomUUID().toString(), task.mode)
            engine.sessionPersonaId = task.personaId
        }
        val runningId = engine.sessionId ?: return ScheduledStart.Failed("No chat to run in.")
        scheduledTask = task
        engine.scheduledRun = true
        currentRunIsVoice = false
        val msg = buildUserMessage(task.prompt, attachments)
        engine.history += msg
        appendTranscript(MessageKind.USER, userDisplayText(task.prompt, msg, attachments), attachments = attachments)
        // Main.immediate: executeRun marks the run busy and starts the keep-alive
        // service before this returns, while the alarm's grace period still holds.
        agentJob = scope.launch { executeRun(task.mode, runningId) }
        return ScheduledStart.Started(runningId)
    }

    /**
     * Replaces the user message [targetId] in [view] with [text] and
     * [attachments] (null keeps the original ones), drops everything after it
     * and runs the agent again.
     */
    internal fun edit(view: ViewedChat, targetId: Long, text: String, attachments: List<ComposerAttachment>?) {
        currentRunIsVoice = false
        // Cancel any in-flight edit/run before overwriting the reference, so a
        // rapid second tap can't leave two coroutines truncating the same history.
        agentJob?.cancel()
        agentJob = scope.launch {
            // Re-check the busy guard inside the coroutine: a second invocation can
            // slip past the caller's synchronous check (isBusy only becomes true once
            // executeRun runs), so refuse rather than interleave two truncations.
            if (isRunning) return@launch
            bindForSend(view)
            val transcript = _state.value.transcript
            val target = transcript.firstOrNull { it.id == targetId && it.kind == MessageKind.USER }
                ?: return@launch
            val k = transcript.takeWhile { it.id != targetId }.count { it.kind == MessageKind.USER }
            // History/transcript desync guard (e.g. after compaction the transcript
            // is reset), so a stale target id bails without partial truncation.
            if (k >= userTurnStarts(engine.history).size) return@launch
            val kept = truncateHistoryAtTurn(engine.history, k, dropTurn = true)
            engine.history.clear()
            engine.history.addAll(kept)
            setState {
                it.copy(
                    transcript = transcript.take(transcript.indexOf(target)),
                    activity = null,
                    subAgentRunning = null,
                    subAgentCurrentAction = null
                )
            }
            // Never promote undone work on the share card.
            engine.restoreRunSummaries(emptyList())
            // A previously-sent document keeps its extracted text (the file grant is
            // long gone); a newly-picked one carries its own.
            val editAttachments = attachments ?: target.attachments
            val msg = buildUserMessage(text, editAttachments)
            engine.history += msg
            appendTranscript(
                MessageKind.USER,
                userDisplayText(text, msg, editAttachments),
                attachments = editAttachments
            )
            executeRun(engineAgent, engine.sessionId ?: return@launch)
        }
    }

    /**
     * Truncates [view] so the user message [targetId] becomes the last message.
     * Returns false when there was nothing to revert.
     */
    internal suspend fun revertTo(view: ViewedChat, targetId: Long): Boolean {
        // Cancel any in-flight edit first so a revert can't interleave with a
        // coroutine that is mid-truncation on the same engine history.
        agentJob?.cancel()
        if (isRunning) return false
        bindForSend(view)
        val transcript = _state.value.transcript
        val target = transcript.firstOrNull { it.id == targetId && it.kind == MessageKind.USER }
            ?: return false
        val k = transcript.takeWhile { it.id != targetId }.count { it.kind == MessageKind.USER }
        // History/transcript desync guard (e.g. after compaction the transcript
        // is reset), so a stale target id bails without partial truncation.
        if (k >= userTurnStarts(engine.history).size) return false
        val kept = truncateHistoryAtTurn(engine.history, k, dropTurn = false)
        engine.history.clear()
        engine.history.addAll(kept)
        // Re-derive the context readout from the truncated history, matching
        // the engine's own estimate units so the meter doesn't lie after revert.
        val tokens = kept.sumOf { it.textContent.length / 4 } + AgentEngine.PROMPT_OVERHEAD_TOKENS
        engine.tokenCount = tokens
        // Keep the drawer's live overlay in sync so the reverted session's
        // row doesn't keep showing the pre-truncation count.
        engine.sessionId?.let { sid -> _liveTokenBySession.update { it + (sid to tokens) } }
        setState {
            it.copy(
                transcript = transcript.take(transcript.indexOf(target) + 1),
                tokenCount = tokens,
                activity = null,
                subAgentRunning = null,
                subAgentCurrentAction = null
            )
        }
        // Never promote undone work on the share card.
        engine.restoreRunSummaries(emptyList())
        engine.saveCurrentSession()
        return true
    }

    fun stop() {
        agentJob?.cancel()
    }

    /**
     * Chat [sessionId] is being deleted. If it is the engine's chat, a run in it
     * is stopped and waited for, and nothing of it is saved or notified after,
     * so the run can't bring the deleted chat back or keep working in it.
     */
    internal suspend fun discard(sessionId: String) {
        if (engine.sessionId != sessionId && _state.value.runningSessionId != sessionId) return
        engine.discardSession(sessionId)
        agentJob?.let {
            it.cancel()
            it.join()
        }
    }

    /** Busy-marking + agent run + NonCancellable cleanup. */
    private suspend fun executeRun(agent: AgentMode, runningId: String) {
        val runningTitle = _state.value.transcript.firstOrNull { it.kind == MessageKind.USER }
            ?.text?.take(30) ?: "New Chat"
        setState {
            it.copy(
                isBusy = true,
                runningSessionId = runningId,
                runningSessionTitle = runningTitle,
                backgroundHint = currentBackgroundHint(),
                foregroundControlStatus = null,
                // The next request moves on from whatever the last one ran into.
                upsell = null
            )
        }
        // Issue #105: hold a foreground slot for the run, so Android keeps the
        // process alive if the user leaves mid-task. Started here, while the user
        // who just sent the message is still in Gotcha.
        ChatRunService.start(app, runningChat(runningId))
        runEndedOnError = false
        var stopped = false
        // Everything from here is inside the try, so a Stop that lands during the
        // setup still gets the cleanup below rather than leaving the run "busy".
        try {
            // On disk before the marker: a new chat is otherwise first saved after
            // the model's first reply, so one killed before it would leave the
            // marker pointing at nothing and the request would vanish unreported.
            engine.saveCurrentSession(generateTitle = false)
            // Survives the process: if Android kills it mid-run, the next start says so.
            withContext(Dispatchers.IO) { runMarker.mark(runningId) }
            engine.run(agent)
        } catch (_: CancellationException) {
            stopped = true
            val warning = if (engine.navigationStartedThisRun) {
                " " + app.getString(R.string.runner_interrupted_effects)
            } else ""
            appendTranscript(MessageKind.ERROR, app.getString(R.string.runner_interrupted_by_user) + warning)
            // The interrupt may have orphaned an assistant with tool_calls but no
            // matching tool results. Repair it in NonCancellable before the next
            // turn is built — otherwise the provider 400s every later request.
            withContext(NonCancellable) {
                engine.sanitizeLastOrphanedAssistant()
            }
        } finally {
            withContext(NonCancellable) {
                currentRunIsVoice = false
                // Belt-and-suspenders: an interrupt that slipped past the engine's
                // own sanitize still gets repaired here before persisting.
                engine.sanitizeLastOrphanedAssistant()
                engine.saveCurrentSession(generateTitle = !stopped)
                // A chat deleted mid-run gets no notification or inbox entry.
                val finished = if (engine.isDiscarded(runningId)) {
                    null
                } else {
                    runFinishedNotification(
                        sessionId = runningId,
                        outcome = when {
                            stopped -> RunOutcome.STOPPED
                            runEndedOnError -> RunOutcome.FAILED
                            else -> RunOutcome.DONE
                        }
                    )
                }
                scheduledTask?.let { task ->
                    scheduledTask = null
                    engine.scheduledRun = false
                    val status = when {
                        stopped || engine.isDiscarded(runningId) -> TaskRunStatus.STOPPED
                        runEndedOnError -> TaskRunStatus.FAILED
                        else -> TaskRunStatus.DONE
                    }
                    val error = _state.value.transcript.lastOrNull { it.kind == MessageKind.ERROR }?.text
                        ?.takeIf { status == TaskRunStatus.FAILED }
                    withContext(Dispatchers.IO) {
                        runCatching { ScheduledTaskRuns.recordOutcome(app, task.id, runningId, status, error) }
                    }
                }
                // In the background the ongoing notification turns into the
                // finished one, in the same slot (issue #115).
                if (finished != null) {
                    ChatRunService.finish(app, runningId, finished)
                } else {
                    ChatRunService.stop()
                }
                withContext(Dispatchers.IO) { runMarker.clear() }
                setState {
                    it.copy(
                        isBusy = false,
                        runningSessionId = null,
                        runningSessionTitle = null,
                        backgroundHint = null,
                        activity = null,
                        subAgentRunning = null,
                        subAgentCurrentAction = null
                    )
                }
                agentJob = null
            }
        }
    }

    // ---- Screen → runner ----

    /**
     * From the Activity's onStart/onStop, through the ViewModel. [recreating] is
     * an onStop for a rotation or other configuration change, which is back
     * within a moment and should not raise a notification.
     */
    fun setForeground(foreground: Boolean, recreating: Boolean = false) {
        this.foreground.value = foreground
        if (foreground || !recreating) shownForAccess.value = foreground
        if (foreground) deliverHeldSpecialAccess()
        // A question or confirmation left on screen is out of sight now; back
        // in the app, its dialog is showing again.
        when {
            foreground -> attentionNotifier.cancel()
            !recreating -> notifyNeedsInput()
        }
    }

    /** The user has seen chat [sessionId]: its inbox entries are read (issue #116). */
    fun markChatRead(sessionId: String) {
        scope.launch {
            val changed = withContext(Dispatchers.IO) { localNotificationStore.markChatRead(sessionId) }
            if (changed) _inboxChanges.update { it + 1 }
        }
    }

    /**
     * The chat screen is gone for good (its ViewModel was cleared) while the run
     * may go on. A runtime-permission dialog needs that screen, so an ask still
     * waiting is answered "not granted" now rather than at its timeout. A
     * question or confirmation keeps waiting: its notification reopens Gotcha.
     */
    fun onUiDetached() {
        setState { it.copy(pendingPermission = null) }
        permissionGate?.complete(false)
        permissionGate = null
    }

    fun confirmPendingActions(approved: Boolean) {
        setState { it.copy(pendingConfirmation = null) }
        confirmationGate?.complete(approved)
        confirmationGate = null
    }

    fun submitAnswer(answer: String?) {
        setState { it.copy(pendingQuestion = null) }
        questionGate?.complete(answer ?: "")
        questionGate = null
    }

    /** The in-app dialog's answer to [awaitForegroundControl]. */
    fun answerForegroundControl(allowed: Boolean) {
        setState { it.copy(pendingForegroundControl = null) }
        foregroundControlGate?.complete(allowed)
        foregroundControlGate = null
    }

    /** The Activity's answer to [awaitPermissionGrant]: the system dialog's outcome. */
    fun onPermissionResult(granted: Boolean) {
        setState { it.copy(pendingPermission = null) }
        permissionGate?.complete(granted)
        permissionGate = null
    }

    /** A notification-permission grant mid-run: the hint on screen can now promise one. */
    fun refreshBackgroundHint() {
        setState { if (it.backgroundHint != null) it.copy(backgroundHint = currentBackgroundHint()) else it }
    }

    /** The screen switched chats: a reply to a voice-started run is no longer read aloud. */
    fun clearVoiceFlag() {
        currentRunIsVoice = false
    }

    // ---- Settings / speech ----

    /** Re-reads settings; call after the settings screen saves. */
    fun refreshSettings() {
        settings = settingsRepository.load()
        com.gotcha.data.MemoryStore.ensureDefaults(settings)
        client = if (settings.isConfigured) {
            LLMClient(
                apiKey = settings.effectiveApiKey,
                baseUrl = settings.effectiveBaseUrl,
                model = settings.model,
                context = app,
                apiTimeoutSeconds = settings.apiTimeoutSeconds,
                onUnauthorized = { onSamosaUnauthorized() }
            )
        } else {
            null
        }
        ttsEngine.configureApi(settings.effectiveTtsBaseUrl, settings.effectiveTtsApiKey, settings.ttsProvider)
        val ttsSignature = listOf(
            settings.ttsProvider.name,
            settings.effectiveTtsBaseUrl,
            settings.effectiveTtsApiKey,
            settings.ttsApiModel,
            settings.ttsVoice,
            settings.androidTtsEngine,
            settings.androidTtsVoice,
            settings.effectiveVoiceLanguage.bcp47
        ).joinToString("|")
        if (ttsSignature != lastTtsConfigSignature) {
            lastTtsConfigSignature = ttsSignature
            lastAutoTtsFailureKey = null
        }
        setState { it.copy(isConfigured = settings.isConfigured) }
        observers.forEach { it.onSettingsChanged() }
    }

    /**
     * On a 401 while using Samosa AI, the JWT is expired/blacklisted: drop it so
     * the app returns to the unauthenticated state and prompts sign-in again.
     */
    fun onSamosaUnauthorized() {
        val usingSamosa = settings.provider == LlmProvider.SAMOSA_AI
        if (!usingSamosa) return
        settingsRepository.clearSamosaSession()
        settings = settingsRepository.load()
        client = null
        setState { it.copy(isConfigured = false) }
    }

    private var speakJob: Job? = null
    private var speakGeneration = 0L
    private var ttsFailureAttemptId = 0L
    private var lastAutoTtsFailureKey: TtsAutoFailureKey? = null
    private var lastTtsConfigSignature: String? = null

    private data class TtsAutoFailureKey(
        val sessionId: String?,
        val type: TtsFailureType,
        val provider: AudioProvider,
        val httpCode: Int?,
        val ttsCode: Int?,
        val missingLanguage: Language?,
        val model: String,
        val baseUrl: String,
        val androidEngine: String,
        val androidVoice: String,
        val voice: String
    )

    /** Speak the given text aloud using the configured TTS provider. */
    fun speak(
        text: String,
        isAutoRead: Boolean = false,
        sessionId: String? = _state.value.boundSessionId
    ) {
        val originSessionId = sessionId ?: _state.value.boundSessionId
        val gen = ++speakGeneration
        speakJob?.cancel()
        speakJob = null
        ttsEngine.stop()
        val currentSettings = settings
        val language = currentSettings.effectiveVoiceLanguage
        if (currentSettings.ttsProvider == AudioProvider.NONE) {
            setState { it.copy(isSpeaking = false) }
            val failure = TtsFailures.of(
                TtsFailureType.DISABLED,
                app.stringLookup(),
                provider = AudioProvider.NONE
            )
            publishTtsFailure(failure, text, currentSettings, isAutoRead, originSessionId)
            return
        }
        // Clear any old failure banner as soon as the user retries or starts a new read.
        if (!isAutoRead) {
            setState { it.copy(ttsFailure = null) }
        }
        speakJob = scope.launch {
            setState { it.copy(isSpeaking = true) }
            try {
                val defaultVoice = ttsModels
                    .firstOrNull { it.id == currentSettings.ttsApiModel }
                    ?.defaultVoiceFor(language) ?: "af_heart"
                val voice = currentSettings.ttsVoice.ifBlank { defaultVoice }
                when (
                    val result = ttsEngine.speakResult(
                        text = text,
                        provider = currentSettings.ttsProvider,
                        apiModel = currentSettings.ttsApiModel,
                        voice = voice,
                        language = language,
                        androidEngine = currentSettings.androidTtsEngine,
                        androidVoice = currentSettings.androidTtsVoice
                    )
                ) {
                    is TtsResult.Success -> {
                        if (gen == speakGeneration) {
                            lastAutoTtsFailureKey = null
                            setState { s ->
                                if (!isAutoRead || s.ttsFailure?.sessionId == originSessionId) {
                                    s.copy(ttsFailure = null)
                                } else {
                                    s
                                }
                            }
                        }
                    }
                    is TtsResult.Cancelled -> Unit
                    is TtsResult.Failure -> {
                        if (gen == speakGeneration) {
                            publishTtsFailure(result.failure, text, currentSettings, isAutoRead, originSessionId)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (gen == speakGeneration) {
                    setState { it.copy(isSpeaking = false) }
                    speakJob = null
                }
            }
        }
    }

    /** Retry the text from the currently displayed TTS failure banner. */
    fun retrySpeaking() {
        val failure = _state.value.ttsFailure ?: return
        speak(failure.text, isAutoRead = false, sessionId = failure.sessionId)
    }

    /** Dismiss the inline TTS failure banner without modifying the transcript. */
    fun dismissTtsFailure() {
        setState { it.copy(ttsFailure = null) }
    }

    private fun publishTtsFailure(
        failure: TtsFailure,
        text: String,
        currentSettings: Settings,
        isAutoRead: Boolean,
        sessionId: String?
    ) {
        val key = TtsAutoFailureKey(
            sessionId = sessionId,
            type = failure.type,
            provider = currentSettings.ttsProvider,
            httpCode = failure.httpCode,
            ttsCode = failure.ttsCode,
            missingLanguage = failure.missingLanguage,
            model = currentSettings.ttsApiModel,
            baseUrl = currentSettings.effectiveTtsBaseUrl,
            androidEngine = currentSettings.androidTtsEngine,
            androidVoice = currentSettings.androidTtsVoice,
            voice = currentSettings.ttsVoice
        )
        if (isAutoRead && key == lastAutoTtsFailureKey) return
        if (isAutoRead) lastAutoTtsFailureKey = key
        val ui = TtsFailureUi(
            message = failure.message,
            text = text,
            type = failure.type,
            canRetry = failure.type != TtsFailureType.EMPTY_TEXT && text.isNotBlank(),
            showSettings = failure.type.openSettingsSuggested,
            missingLanguage = failure.missingLanguage,
            attemptId = ++ttsFailureAttemptId,
            sessionId = sessionId
        )
        setState { it.copy(ttsFailure = ui) }
    }

    /** Stop any ongoing TTS speech output and cancel pending synthesis. */
    fun stopSpeaking() {
        speakGeneration++
        speakJob?.cancel()
        speakJob = null
        ttsEngine.stop()
        setState { it.copy(isSpeaking = false) }
    }

    // ---- AgentEvents (engine → screen) ----

    override fun onUi(
        kind: MessageKind,
        text: String,
        imageBase64: String?,
        subAgentSteps: List<String>,
        reasoningContent: String?
    ) {
        appendTranscript(
            kind = kind,
            text = text,
            imageBase64 = imageBase64,
            subAgentSteps = subAgentSteps,
            reasoningContent = reasoningContent
        )
    }

    override fun onImageGenerated(file: java.io.File, previewBase64: String) {
        appendTranscript(MessageKind.TOOL, file.name, imageBase64 = previewBase64, imagePath = file.absolutePath)
    }

    override fun onActivity(activity: String?) {
        setState { it.copy(activity = activity) }
        // Once per round: picks up the chat's title when the first save generates it.
        _state.value.runningSessionId?.let { ChatRunService.update(runningChat(it)) }
    }

    override fun onTokenCount(totalTokens: Int) {
        val engineId = engine.sessionId ?: return
        // Publish live to the drawer so the running session's row updates in
        // the same frame, without waiting for the disk save at end-of-round.
        _liveTokenBySession.update { it + (engineId to totalTokens) }
        setState { it.copy(tokenCount = totalTokens) }
        // Best-effort disk write so a crash mid-run doesn't lose the count.
        scope.launch { engine.saveCurrentSession() }
    }

    override fun onAssistantReply(text: String) {
        signalReplyArrived()
        val shouldRead = settings.autoReadReplies || (currentRunIsVoice && settings.autoReadVoiceReplies)
        if (shouldRead) {
            speak(text, isAutoRead = true, sessionId = engine.sessionId ?: _state.value.boundSessionId)
        }
        currentRunIsVoice = false
    }

    override fun onRunSummary(runSummary: com.gotcha.data.RunSummary) {
        if (runSummary.succeeded) com.gotcha.upsell.UpsellStore(settingsRepository.prefs).recordSuccessfulRun()
    }

    override val showsUpsell: Boolean get() = true

    override fun onUpsell(reason: com.gotcha.upsell.UpsellReason) {
        val sessionId = engine.sessionId ?: return
        val anyone = com.gotcha.upsell.Upsell.audience(app, settings)
        val audience = if (reason == com.gotcha.upsell.UpsellReason.LIMITS) {
            com.gotcha.upsell.Upsell.limitsAudience(anyone, settings.provider)
        } else {
            anyone
        }
        if (audience == com.gotcha.upsell.UpsellAudience.NONE) return
        setState { it.copy(upsell = ChatUpsell(sessionId, audience, reason)) }
    }

    /** The user closed the nudge under the chat. */
    fun dismissUpsell() {
        setState { it.copy(upsell = null) }
    }

    override fun onSubAgentUpdate(running: String?, currentAction: String?) {
        setState { it.copy(subAgentRunning = running, subAgentCurrentAction = currentAction) }
    }

    /**
     * A special-access marker opens its Settings screen, which only a started
     * Activity can do: launched from behind another app it is blocked, and with
     * no Activity at all the event has no collector. So the marker is held while
     * Gotcha is out of sight and handed over at the next onStart, as long as
     * that is within [HELD_ACCESS_MS] (issue #133). App navigation hits this
     * whenever it stops on a missing access with another app in front.
     */
    override fun onPermissionRequest(marker: String) {
        heldSpecialAccess.set(marker to SystemClock.elapsedRealtime())
        // Read after the write: either this sees the foreground or the
        // setForeground(true) racing it sees the marker, so it is never stranded.
        if (appInForeground) deliverHeldSpecialAccess()
    }

    private val specialAccessWait = SpecialAccessWait(
        isGranted = ::isSpecialAccessGranted,
        visible = shownForAccess,
        timeoutMs = SPECIAL_ACCESS_TIMEOUT_MS,
        pollMs = SPECIAL_ACCESS_POLL_MS,
        settleMs = SPECIAL_ACCESS_SETTLE_MS
    )

    /**
     * Wait for the user to actually grant a special-access marker; see
     * [SpecialAccessWait]. A marker that can't be checked is not waited on.
     *
     * Returns whether the grant is in place.
     */
    override suspend fun awaitSpecialAccessGrant(marker: String): Boolean = specialAccessWait.await(marker)

    override suspend fun requestSpecialAccess(marker: String): Boolean = try {
        specialAccessWait.await(marker) { onPermissionRequest(marker) }
    } finally {
        // A cancelled or expired request must never launch Settings on a later onStart.
        heldSpecialAccess.updateAndGet { pending -> pending?.takeUnless { it.first == marker } }
    }

    /** Whether [marker] is granted right now; null when it can't be told. */
    override fun isSpecialAccessGranted(marker: String): Boolean? = SpecialAccessCheck.isGranted(app, marker)

    private fun deliverHeldSpecialAccess() {
        val (marker, heldAt) = heldSpecialAccess.getAndSet(null) ?: return
        if (SystemClock.elapsedRealtime() - heldAt <= HELD_ACCESS_MS) _permissionRequests.tryEmit(marker)
    }

    /**
     * A tool needs a runtime permission right now. The Activity collecting
     * [RunState.pendingPermission] explains why and raises the system dialog,
     * then answers through [onPermissionResult].
     *
     * A runtime dialog can only be raised by a foreground Activity. A
     * backgrounded run waits [FOREGROUND_RETURN_MS] for Gotcha to come back —
     * app navigation relaunches it as it finishes and then hands up the
     * permission it hit, and the ask would otherwise beat onStart (issue #133).
     * Still out of sight after that, it says "not granted" rather than stall the
     * agent behind a prompt nobody can see; the tool's own error message
     * already tells the model (and, on screen, the user) what is missing.
     */
    override suspend fun awaitPermissionGrant(permission: String): Boolean {
        if (withTimeoutOrNull(FOREGROUND_RETURN_MS) { foreground.first { it } } == null) return false
        val gate = CompletableDeferred<Boolean>()
        permissionGate = gate
        setState { it.copy(activity = null, pendingPermission = permission) }

        val granted = withTimeoutOrNull(GATE_TIMEOUT_MS) { gate.await() } ?: false

        setState { it.copy(pendingPermission = null) }
        permissionGate = null
        return granted
    }

    /** Compaction dropped the LLM history; clear the transcript to match. */
    override fun onHistoryReset() {
        nextTranscriptId = 0
        setState { it.copy(transcript = emptyList()) }
    }

    /**
     * Pauses the run on the agent's question. Answering often means leaving
     * Gotcha first (to run a command in Termux, say), so the question waits
     * [QUESTION_TIMEOUT_MS] rather than the other gates' two minutes, and a
     * notification says so whenever Gotcha is out of sight (issue #108).
     */
    override suspend fun awaitQuestionAnswer(question: PendingQuestion): String {
        val gate = CompletableDeferred<String>()
        questionGate = gate
        setState { it.copy(activity = null, pendingQuestion = question) }
        if (!appInForeground) notifyNeedsInput()
        return try {
            withTimeoutOrNull(QUESTION_TIMEOUT_MS) { gate.await() } ?: ""
        } finally {
            attentionNotifier.cancel()
            setState { it.copy(pendingQuestion = null) }
            questionGate = null
        }
    }

    override suspend fun awaitConfirmation(toolNames: List<String>, description: String): Boolean {
        val gate = CompletableDeferred<Boolean>()
        confirmationGate = gate
        setState {
            it.copy(activity = null, pendingConfirmation = PendingConfirmation(toolNames, description))
        }
        if (!appInForeground) notifyNeedsInput()
        return try {
            withTimeoutOrNull(GATE_TIMEOUT_MS) { gate.await() } ?: false
        } finally {
            attentionNotifier.cancel()
            confirmationOverlay.dismiss()
            setState { it.copy(pendingConfirmation = null) }
            confirmationGate = null
        }
    }

    /**
     * The once-per-request ask before Gotcha controls another app (issue #98).
     * Out of the app the in-app dialog can't be seen, so the same question is
     * also drawn over whatever is on screen; either answer counts.
     */
    override suspend fun awaitForegroundControl(request: ForegroundControlRequest): Boolean {
        val gate = CompletableDeferred<Boolean>()
        foregroundControlGate = gate
        setState { it.copy(activity = null, pendingForegroundControl = request) }
        if (!appInForeground) notifyNeedsInput()
        return try {
            withTimeoutOrNull(GATE_TIMEOUT_MS) { gate.await() } ?: false
        } finally {
            attentionNotifier.cancel()
            confirmationOverlay.dismiss()
            setState { it.copy(pendingForegroundControl = null) }
            foregroundControlGate = null
        }
    }

    override fun onForegroundControlChanged(active: Boolean, appLabel: String?) {
        if (active) {
            val text = ForegroundControlRequest.controllingMessage(appLabel, app.stringLookup())
            setState { it.copy(foregroundControlStatus = text) }
            foregroundControlIndicator.showControlling(text)
        } else {
            setState { it.copy(foregroundControlStatus = app.getString(ForegroundControlRequest.DONE_MESSAGE)) }
            // In the app the status line says it; outside, the card over their app does.
            if (appInForeground) {
                foregroundControlIndicator.dismiss()
            } else {
                foregroundControlIndicator.showDone(app.getString(ForegroundControlRequest.DONE_MESSAGE))
            }
        }
    }

    override fun onScreenCaptureChrome(hide: Boolean) {
        foregroundControlIndicator.setCaptureHidden(hide)
    }

    // ---- Notifications ----

    /**
     * Tells the user, out of the app, that the run is paused on a question or
     * confirmation they can't see (issue #108). The foreground-control ask is
     * drawn over whatever app is in front instead; without "Display over other
     * apps" it gets the notification too, or the run would sit out the gate's
     * timeout with nothing on screen.
     */
    private fun notifyNeedsInput() {
        val state = _state.value
        val foregroundControl = state.pendingForegroundControl
        val gate = foregroundControlGate
        if (foregroundControl != null && gate != null && confirmationOverlay.canShow()) {
            confirmationOverlay.show(
                summary = foregroundControl.promptText(app.stringLookup()),
                onAllow = { gate.complete(true) },
                onDeny = { gate.complete(false) },
                title = foregroundControl.title(app.stringLookup()),
                allowLabel = app.getString(ForegroundControlRequest.ALLOW_LABEL),
                denyLabel = app.getString(ForegroundControlRequest.DENY_LABEL)
            )
            return
        }
        val kind = when {
            state.pendingQuestion != null -> AttentionKind.QUESTION
            state.pendingConfirmation != null -> AttentionKind.CONFIRMATION
            foregroundControl != null -> AttentionKind.CONFIRMATION
            else -> return
        }
        val sessionId = state.runningSessionId ?: engine.sessionId ?: return
        // Issue #100: a chat kept out of notifications is not named, nor is its question.
        val named = mayNameChat(sessionId)
        attentionNotifier.notify(
            sessionId = sessionId,
            kind = kind,
            chatTitle = engine.currentTitle(),
            question = state.pendingQuestion?.question,
            preview = settings.chatCompletionPreview,
            named = named
        )
    }

    /** Issue #100: whether a notification about the engine's chat [sessionId] may name it. */
    private fun mayNameChat(sessionId: String): Boolean =
        settings.notificationsMentionChats &&
            !localNotificationStore.isChatSensitive(sessionId, engine.sessionPersonaId)

    /**
     * The run in [sessionId] as its ongoing notification shows it: the chat's
     * title once one is generated, until then the start of the first message,
     * cut at a word.
     */
    private fun runningChat(sessionId: String): RunningChat {
        val title = engine.generatedTitle
            ?: ChatTitle.openingText(engine.history)?.let(::shortTitle)
            ?: ChatTitle.fallback(engine.history)
        return RunningChat(sessionId, title.takeIf { mayNameChat(sessionId) })
    }

    private fun currentBackgroundHint(): String = backgroundHintText(
        vibrate = settings.notifyVibrationEnabled,
        chime = settings.notifyChimeEnabled,
        notify = settings.chatCompletionNotificationsEnabled && completionNotifier.canPost(),
        text = app.stringLookup()
    )

    /**
     * Buzz/chime as a reply lands. The chat screen has no spoken "I'm done"
     * unless auto-read is on, so without this a reply that arrives while the
     * user is elsewhere goes unnoticed.
     */
    private fun signalReplyArrived() {
        if (runEndedOnError) {
            CompletionFeedback.error(app)
        } else {
            CompletionFeedback.replyArrived(
                context = app,
                vibrate = settings.notifyVibrationEnabled,
                chime = settings.notifyChimeEnabled
            )
        }
    }

    /**
     * The run in [sessionId] just ended. Returns the task-finished notification,
     * with its inbox entry added, when the user is away from Gotcha; in the
     * foreground the reply buzz is enough, and this returns null. Called once
     * per run, from [executeRun]'s cleanup, so a run never produces two — the
     * engine reports text mid-run too, which is why this is not driven by
     * [onAssistantReply].
     */
    private fun runFinishedNotification(sessionId: String, outcome: RunOutcome): Notification? {
        if (appInForeground || !settings.chatCompletionNotificationsEnabled) return null
        if (!completionNotifier.canPost()) return null
        val reply = _state.value.transcript.lastOrNull {
            it.kind == MessageKind.ASSISTANT || it.kind == MessageKind.ERROR
        }?.text
        // Issue #100: a chat kept out of notifications, or chats not to be named
        // at all, get a notification that says only that a task finished.
        val named = mayNameChat(sessionId)
        // A scheduled run is named after its task (issue #132), which says more than a new chat's title.
        val chatTitle = scheduledTask?.name ?: engine.currentTitle()
        val title = if (named) {
            ChatCompletionNotifier.notificationTitle(chatTitle, outcome, app.stringLookup())
        } else {
            app.getString(ChatCompletionNotifier.anonymousTitle(outcome))
        }
        val entryId = localNotificationStore.addEntry(
            category = NotificationCategory.TASK_FINISHED,
            title = title,
            body = app.getString(ChatCompletionNotifier.defaultBody(outcome)),
            target = NotificationTarget.Chat(sessionId)
        )
        return completionNotifier.build(
            sessionId = sessionId,
            chatTitle = chatTitle,
            outcome = outcome,
            reply = reply,
            preview = settings.chatCompletionPreview,
            named = named,
            inboxEntryId = entryId
        )
    }

    // ---- Startup ----

    /**
     * Issue #105: the last run died with the process, most likely killed by
     * Android while Gotcha was in the background. Its chat gets a notice at the
     * end, its history is repaired so the chat can go on, and the inbox gets an
     * entry that opens it. Gotcha still starts on a fresh chat, as always.
     */
    private suspend fun reportInterruptedRun() {
        val sessionId = runMarker.interruptedSession() ?: return
        historyRepository.loadSession(sessionId)?.let { session ->
            val pendingNavigation = session.messages.lastOrNull { it.role == "assistant" }
                ?.toolCalls.orEmpty().any { it.function.name == "navigate_app" }
            val warning = if (pendingNavigation) " " + app.getString(R.string.runner_interrupted_effects) else ""
            // A legacy chat without a saved transcript is rebuilt from its history on
            // open; a lone notice would replace all of it.
            val shown = if (session.displayMessages.isEmpty()) {
                session.displayMessages
            } else {
                val nextId = session.displayMessages.maxOf { it.id } + 1
                session.displayMessages + UiMessage(
                    nextId, MessageKind.ERROR,
                    app.getString(R.string.runner_interrupted_notice) + warning
                )
            }
            historyRepository.saveSession(
                session.copy(messages = closeOrphanedToolCalls(session.messages), displayMessages = shown),
                touch = false
            )
            val named = settings.notificationsMentionChats &&
                !localNotificationStore.isChatSensitive(sessionId, session.personaId)
            localNotificationStore.addEntry(
                category = NotificationCategory.TASK_FINISHED,
                title = if (named) {
                    app.getString(
                        R.string.runner_interrupted_title,
                        ChatTitle.display(session.title, app.stringLookup())
                    )
                } else {
                    app.getString(R.string.runner_interrupted_title_anonymous)
                },
                body = app.getString(R.string.runner_interrupted_inbox_body),
                target = NotificationTarget.Chat(sessionId)
            )
            _inboxChanges.update { it + 1 }
        }
        withContext(Dispatchers.IO) { runMarker.clear() }
    }

    /**
     * One-time migration: rename any pre-existing UUID-named chat working dirs
     * to the readable "Slug_shortId" scheme. The "done" flag is only persisted
     * once every session was handled, so a partial migration (a rename blocked by
     * a missing storage grant, say) is retried on the next launch instead of
     * leaving UUID-named dirs stranded forever.
     */
    private suspend fun migrateChatDirsIfNeeded() {
        val prefs = settingsRepository.prefs
        if (prefs.getBoolean(MIGRATED_CHAT_DIRS_KEY, false)) return
        val sessions = historyRepository.listSessions()
        val chatsRoot = com.gotcha.data.GotchaStorage.chatsRoot()
        var allMigrated = true
        for (session in sessions) {
            try {
                val rawDir = java.io.File(chatsRoot, session.id)
                if (!rawDir.exists() || !rawDir.isDirectory) continue
                val target = java.io.File(
                    chatsRoot,
                    com.gotcha.data.GotchaStorage.chatDirName(session.title, session.id)
                )
                // An already-migrated target is not a failure: keep the raw dir
                // out of the way rather than clobbering the renamed one.
                if (!rawDir.renameTo(target) && !target.isDirectory) {
                    allMigrated = false
                    android.util.Log.w("Gotcha", "migrateChatDirsIfNeeded: rename failed for ${session.id}")
                }
            } catch (e: Exception) {
                allMigrated = false
                android.util.Log.w("Gotcha", "migrateChatDirsIfNeeded: failed for ${session.id}", e)
            }
        }
        if (allMigrated) prefs.edit().putBoolean(MIGRATED_CHAT_DIRS_KEY, true).apply()
    }

    companion object {
        const val GATE_TIMEOUT_MS = 120_000L

        /** How long a permission ask waits for Gotcha to come to the front. */
        const val FOREGROUND_RETURN_MS = 3_000L

        /**
         * How long a special-access grant is waited for before the run gives up.
         * Long enough to find the toggle in Android Settings and flip it; short
         * enough that a run abandoned there eventually reports what is missing.
         * Five minutes matches the other blocking gates.
         */
        const val SPECIAL_ACCESS_TIMEOUT_MS = 300_000L

        /** How often the grant is re-checked while waiting (cheap, no I/O). */
        const val SPECIAL_ACCESS_POLL_MS = 500L

        /**
         * How long a grant gets to show up once the user is back from Settings
         * without it, before the wait answers no. Some toggles land a moment late.
         */
        const val SPECIAL_ACCESS_SETTLE_MS = 1_500L

        /**
         * How long a special-access ask made out of sight waits for Gotcha to
         * come back; see [onPermissionRequest]. Later than this, a Settings
         * screen opening on its own would be a surprise.
         */
        const val HELD_ACCESS_MS = 120_000L

        /** How long a question waits; see [awaitQuestionAnswer]. */
        const val QUESTION_TIMEOUT_MS = 600_000L

        private const val MIGRATED_CHAT_DIRS_KEY = "migrated_chat_dirs_v1"

        /** Ends the chat of a run that died with the process; see [reportInterruptedRun]. */

        @Volatile
        private var fallback: ChatRunner? = null

        /** The process's runner: [GotchaApp]'s, or one of its own under another Application. */
        fun of(app: Application): ChatRunner =
            (app as? GotchaApp)?.chatRunner ?: fallback ?: synchronized(this) {
                fallback ?: ChatRunner(app).also { fallback = it }
            }
    }
}

/** The next free id after [messages]. */
private fun nextIdAfter(messages: List<UiMessage>): Long = messages.maxOfOrNull { it.id }?.plus(1) ?: 0L

/**
 * True when [ChatSession.title] is still the legacy truncated-first-message
 * fallback rather than an LLM-generated title, so it's eligible to be
 * (re)generated next time the session is saved.
 */
internal fun ChatSession.isFallbackTitle(): Boolean =
    title.isBlank() || title == ChatTitle.fallback(messages)

/**
 * Builds the LLM user message for the given prompt and attachments: every
 * document's text joins the prompt in the first text part, and every image
 * follows as its own image part.
 */
internal fun buildUserMessage(text: String, attachments: List<ComposerAttachment>): ChatMessage {
    if (attachments.isEmpty()) return ChatMessage(role = "user", content = JsonPrimitive(text))
    val documents = attachments.filterIsInstance<ComposerAttachment.Document>().map {
        DocumentPart(it.attachment.name, it.attachment.mimeType, it.attachment.text, it.attachment.pageCount)
    }
    val images = attachments.filterIsInstance<ComposerAttachment.Image>().map { it.base64 }
    return attachmentsUserMessage(text, documents, images, imageFormat = "jpeg")
}

/**
 * The transcript label for a sent message: the prompt text, or a placeholder
 * when the message is attachment-only. Messages with documents show the
 * prompt rather than the extracted bodies; image-only messages show a
 * placeholder, never the whitespace text part sent to the model.
 */
internal fun userDisplayText(userText: String, msg: ChatMessage, attachments: List<ComposerAttachment>): String =
    when {
        attachments.isEmpty() -> msg.textContent
        attachments.none { it is ComposerAttachment.Document } -> userText.ifEmpty {
            if (attachments.size == 1) "(image attached)" else "(files attached)"
        }
        else -> userText.ifEmpty {
            if (attachments.size == 1) "(document attached)" else "(files attached)"
        }
    }
