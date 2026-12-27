package com.gotcha.service

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.gotcha.R
import com.gotcha.agent.AgentEngine
import com.gotcha.agent.AgentEvents
import com.gotcha.agent.ForegroundControlRequest
import com.gotcha.agent.MessageKind
import com.gotcha.agent.PendingQuestion
import com.gotcha.agent.ScreenSnapshot
import com.gotcha.agent.friendlyAgentError
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.CompletionFeedback
import com.gotcha.audio.SttEngine
import com.gotcha.audio.SttFailure
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.SttFailures
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.TtsFailure
import com.gotcha.audio.TtsFailureType
import com.gotcha.audio.TtsFailureUi
import com.gotcha.audio.TtsFailures
import com.gotcha.audio.TtsResult
import com.gotcha.audio.VoiceCapture
import com.gotcha.audio.VoiceFailureUi
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceInputPhase
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.data.ChatHistoryRepository
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.Language
import com.gotcha.i18n.SpokenPhrases
import com.gotcha.i18n.stringLookup
import com.gotcha.llm.ChatMessage
import com.gotcha.llm.LLMClient
import com.gotcha.llm.visionUserMessage
import com.gotcha.tools.AgentMode
import com.gotcha.tools.Category
import com.gotcha.tools.GotchaSettingsUpdate
import com.gotcha.tools.ToolCategories
import com.gotcha.tools.ToolResult
import com.gotcha.tools.mergeProfileUpdate
import com.gotcha.ui.ConfirmationOverlay
import com.gotcha.ui.ForegroundControlIndicator
import com.gotcha.ui.ScreenReadFlashOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

enum class CallState { IDLE, STARTING, READY, LISTENING, THINKING, SPEAKING, WAITING_USER, PAUSED, ENDING }

data class CallTranscriptItem(val id: Long, val kind: MessageKind, val text: String)

/**
 * A push-to-talk voice "call" with the full agent. Mic is off by default.
 * User taps a mic button to start recording, taps again to stop and send.
 * The transcript goes through [AgentEngine] with tools, the reply is spoken
 * (TTS), and the mic returns to the off state — ready for the next tap.
 *
 * Call sessions persist to a separate "calls" directory (never the main chat
 * list) and are deleted — history and working dir — when the call ends.
 */
@Suppress("LargeClass", "TooManyFunctions")
class CallSessionController(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val settingsRepository: SettingsRepository,
    private val sttEngine: SttEngine,
    private val ttsEngine: TtsEngine
) : AgentEvents {

    private val callsRepo = ChatHistoryRepository(appContext, "calls")

    /**
     * App-scoped voice recordings: the call's audio outlives the service, the
     * mic session and the screen, so Retry can re-send the same file.
     */
    private val voice: VoiceInputController = VoiceInputController.of(appContext)

    /** Serializes capture ownership checks against endCall/stopAgent transitions. */
    private val captureTransitionLock = Any()

    /** The push-to-talk or hands-free recording being captured, if any. */
    private var callCapture: VoiceCapture? = null

    /** The Android-recognizer push-to-talk session, if any (no audio to keep). */
    private var callRecognizerRecording: VoiceRecording? = null

    /** Recording ID for an API transcription kicked off by [stopMic] or [retryVoiceTranscription]. */
    private var pendingCallTranscriptionId: String? = null

    /**
     * Partial text to carry into the next recognizer session. A "Try again"
     * re-records (the recognizer exposes no audio) but must not throw away what
     * it already heard, so the new attempt inherits it until it wins or fails.
     */
    private var carryPartial: String = ""

    /**
     * The sticky voice failure for the call window, if any. Combines the
     * push-to-talk and hands-free origins: a call only ever runs one of them.
     */
    val voiceFailure: StateFlow<VoiceFailureUi?> = voice.states
        .map { states ->
            states[VoiceOrigin.CALL_PTT]?.failure ?: states[VoiceOrigin.CALL_HANDS_FREE]?.failure
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** True while either call origin is finalizing or transcribing speech (including Retry). */
    val isVoiceTranscribing: StateFlow<Boolean> = voice.states
        .map { states ->
            states[VoiceOrigin.CALL_PTT]?.phase == VoiceInputPhase.TRANSCRIBING ||
                states[VoiceOrigin.CALL_HANDS_FREE]?.phase == VoiceInputPhase.TRANSCRIBING
        }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /**
     * The failure right now, without waiting for the flow to collect. Retry and
     * Cancel must act on the failure the user is looking at, even in the same
     * frame it appeared.
     */
    fun currentVoiceFailure(): VoiceFailureUi? =
        voice.states.value[VoiceOrigin.CALL_PTT]?.failure
            ?: voice.states.value[VoiceOrigin.CALL_HANDS_FREE]?.failure
    private val confirmationOverlay = ConfirmationOverlay(appContext)
    private val screenReadFlash = ScreenReadFlashOverlay(appContext)
    private val foregroundControlIndicator = ForegroundControlIndicator(appContext)

    /** Survives service teardown so end-of-call deletion always completes. */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var engine: AgentEngine? = null
    private var loopJob: Job? = null
    private var greetingJob: Job? = null
    private var currentTurnJob: Job? = null
    private var retrySpeechJob: Job? = null
    private var nextTranscriptId = 0L
    @Volatile
    private var callToken = 0L
    @Volatile
    private var turnGeneration = 0L
    @Volatile
    private var speechGeneration = 0L
    private var ttsFailureAttemptId = 0L

    @Volatile
    private var activeImportantSpeech = false

    private val _ttsFailure = MutableStateFlow<TtsFailureUi?>(null)
    val ttsFailure: StateFlow<TtsFailureUi?> = _ttsFailure.asStateFlow()

    /** Bounded timeouts so calls never hang in STARTING/THINKING/SPEAKING/WAITING_USER. */
    internal var shortSpeechTimeoutMs = 20_000L
    internal var replySpeechTimeoutBaseMs = 25_000L
    internal var replySpeechTimeoutPerCharMs = 200L
    internal var replySpeechTimeoutMaxMs = 180_000L

    /**
     * Reused LLM client so the in-memory [com.gotcha.llm.LLMCache] survives
     * across turns within a call (mirrors ChatViewModel's single `client`).
     * Rebuilt only when the settings it depends on change; tracked by
     * [cachedClientFingerprint] so [buildClient] can detect staleness.
     * Pair reads and writes go through [clientCacheLock] so concurrent callers
     * (main thread via `startCall`, engine coroutine via `clientProvider`)
     * cannot both observe a stale fingerprint and build two clients.
     */
    private var cachedClient: LLMClient? = null
    private var cachedClientFingerprint: String? = null
    private val clientCacheLock = Any()

    /** Gate for [awaitQuestionAnswer]: completed when the user taps mic stop. */
    private var questionGate: CompletableDeferred<String>? = null

    @Volatile
    private var pendingReply: String? = null

    /** Fire-and-forget TTS narration for tool progress (preemptible). */
    private var narrationJob: Job? = null
    private var lastNarrationTimeMs = 0L
    private var lastNarratedCategory: Category? = null

    /** Set only for a call started by the wake word. */
    private var autoEndOnReply = false

    /**
     * True once a narration TTS failure has been surfaced in the current call,
     * so a broken Text-to-Speech setup shows one error card instead of a fresh
     * one for every narrated tool step (repeats are only logged).
     */
    private var narrationErrorReported = false

    /** A missing Android voice is reported once per call; every reply would fail the same way. */
    private var voiceMissingReported = false

    /**
     * Hands-free mode for wake-word calls: the mic opens by itself once the
     * call-started announcement is done and a VAD stops it after ~3 s of
     * silence. Normal (long-press) calls leave this false and keep PTT.
     * Written on the main thread, read by the [handsFreeAutoListen] loop on a
     * background dispatcher — volatile so both observe the same value.
     */
    @Volatile
    private var handsFree = false

    /** True while the active call is hands-free (wake-word started). */
    val isHandsFree: Boolean
        get() = handsFree

    /** Drives hands-free listening; null when no hands-free call is active. */
    private var handsFreeAutoListen: Job? = null

    private val _state = MutableStateFlow(CallState.IDLE)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _transcript = MutableStateFlow<List<CallTranscriptItem>>(emptyList())
    val transcript: StateFlow<List<CallTranscriptItem>> = _transcript.asStateFlow()

    /** Engine activity / sub-agent progress for the chat window header. */
    private val _statusLine = MutableStateFlow<String?>(null)
    val statusLine: StateFlow<String?> = _statusLine.asStateFlow()

    /** Set by the service: hide/show the ball + chat window around screen capture. */
    var onCaptureChrome: (hide: Boolean) -> Unit = { }

    /** Set by the service: surface a start-call failure to the user. */
    var onError: (String) -> Unit = { }

    /** Set by the service: update the mic-button ring color during tool execution. */
    var onActionRingColor: (Int?) -> Unit = { }

    fun isActive(): Boolean = _state.value != CallState.IDLE && _state.value != CallState.ENDING

    /**
     * Start a new call. Returns false (after reporting through [onError])
     * when configuration or permissions prevent it.
     */
    fun startCall(): Boolean {
        if (isActive()) return false
        if (panelOwnsMic()) {
            onError(appContext.getString(R.string.voice_mic_in_use_panel))
            return false
        }
        // A previous call's mic/storage error has no recording behind it. It
        // must not make the new call look broken or block its mic.
        clearBlankCallFailures()
        if (buildClient() == null) {
            onError(appContext.getString(R.string.call_error_no_api_key))
            return false
        }
        val micGranted = ContextCompat.checkSelfPermission(
            appContext, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            onError(appContext.getString(R.string.call_error_no_mic))
            return false
        }

        val s = settingsRepository.load()
        val sttError = audioConfigError(
            appContext.getString(R.string.call_stt_label),
            s.sttProvider,
            s.effectiveSttBaseUrl,
            s.sttApiModel
        )
        if (sttError != null) {
            onError(sttError)
            return false
        }
        val ttsError = audioConfigError(
            appContext.getString(R.string.call_tts_label),
            s.ttsProvider,
            s.effectiveTtsBaseUrl,
            s.ttsApiModel
        )
        if (ttsError != null) {
            onError(ttsError)
            return false
        }

        sttEngine.configureApi(s.effectiveSttBaseUrl, s.effectiveSttApiKey)
        sttEngine.configureAndroid(s.androidSttService, s.androidSttOnDeviceOnly)
        ttsEngine.configureApi(s.effectiveTtsBaseUrl, s.effectiveTtsApiKey, s.ttsProvider)

        val newEngine = AgentEngine(
            appContext = appContext,
            events = this,
            historyRepository = callsRepo,
            settingsProvider = { settingsRepository.load() },
            clientProvider = { buildClient() },
            onUpdateUserProfile = { update ->
                val merged = mergeProfileUpdate(settingsRepository.load(), update)
                    ?: return@AgentEngine ToolResult.ok("No material change — profile left as is.")
                settingsRepository.save(merged.updated)
                ToolResult.ok(
                    "Updated " + merged.changedFields.joinToString(", ") + ". " +
                        "The new value will be used from the next message."
                )
            },
            onUpdateGotchaSettings = { plan ->
                // settingsProvider reloads every round, so the next turn already sees this.
                com.gotcha.tools.saveApprovedSettings(appContext, settingsRepository, plan)
                ToolResult.ok(GotchaSettingsUpdate.appliedMessage(plan))
            },
            workingDirRoot = CALLS_WORKING_ROOT,
            runSurface = com.gotcha.telemetry.RunSurface.CALL
        )
        newEngine.sessionId = java.util.UUID.randomUUID().toString()
        newEngine.callMode = true
        // Stable server-side prompt-cache key shared by every call: the static
        // system prompt + <env> prefix is byte-identical across calls, so the
        // provider can reuse its cached KV instead of re-warming per call. The
        // random sessionId above stays as the per-call file/working-dir identity.
        newEngine.promptCacheKey = CALL_PROMPT_CACHE_KEY
        newEngine.setupWorkingDir()
        engine = newEngine
        callStartedAt = android.os.SystemClock.elapsedRealtime()
        callTrigger = if (handsFree) {
            com.gotcha.telemetry.CallTrigger.WAKE_WORD
        } else {
            com.gotcha.telemetry.CallTrigger.BALL
        }
        narrationErrorReported = false
        voiceMissingReported = false
        _ttsFailure.value = null
        activeImportantSpeech = false
        val token: Long
        val speechGen: Long
        synchronized(captureTransitionLock) {
            token = ++callToken
            turnGeneration++
            pendingCallTranscriptionId = null
            speechGen = ++speechGeneration
        }
        greetingJob?.cancel()
        _state.value = CallState.STARTING
        val startedGreeting = scope.launch {
            val job = currentCoroutineContext()[Job]
            try {
                val language = s.effectiveVoiceLanguage
                when (val result = speakImportant(startGreeting(handsFree, language), language, token, speechGen)) {
                    is TtsResult.Success -> Unit
                    is TtsResult.Cancelled -> Unit
                    is TtsResult.Failure -> if (isCallCurrent(token) && speechGen == speechGeneration) {
                        reportSpeechFailure(result.failure, isReply = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (greetingJob === job) greetingJob = null
                if (isCallCurrent(token) && speechGen == speechGeneration && _state.value == CallState.STARTING) {
                    _state.value = CallState.READY
                    if (!handsFree) {
                        startMic()
                    }
                }
            }
        }
        greetingJob = startedGreeting
        return true
    }

    /**
     * The first thing the user hears when a call starts. A wake-word call gets
     * the short single-word acknowledgment ([SpokenPhrases.wakeWordAcknowledged])
     * — the user just said "Hey Gotcha", so a full "call started" sentence makes
     * the wake word feel ignored and delays the mic opening. A normal long-press
     * call gets [SpokenPhrases.callStarted], which tells them the PTT session is
     * live. [handsFree] is already true by the time [startWakeWordCall] reaches
     * [startCall].
     */
    internal fun startGreeting(handsFree: Boolean, language: Language): String =
        if (handsFree) {
            SpokenPhrases.wakeWordAcknowledged(language)
        } else {
            SpokenPhrases.callStarted(language)
        }

    fun startWakeWordCall(): Boolean {
        // Checked before the flags move: a refused wake-word call must leave
        // the controller exactly as it was, with the panel still recording.
        if (panelOwnsMic()) {
            onError(appContext.getString(R.string.voice_mic_in_use_panel))
            return false
        }
        handsFree = true
        autoEndOnReply = true
        if (!startCall()) {
            handsFree = false
            autoEndOnReply = false
            return false
        }
        startHandsFreeAutoListen()
        return true
    }

    /**
     * Auto-opens the mic whenever the agent is waiting for input (after the
     * call-started announcement, or when it asks a question) and stops it once
     * the user has finished speaking. Every decision past the mic stop reuses
     * the exact same downstream as push-to-talk ([finishTurn]).
     */
    private fun startHandsFreeAutoListen() {
        handsFreeAutoListen?.cancel()
        handsFreeAutoListen = scope.launch {
            val listenJob = currentCoroutineContext()[Job]
            try {
                var silentStrikes = 0
                while (isActive && handsFree && this@CallSessionController.isActive() && awaitHandsFreeInput()) {
                    // Remember why the mic opened so a blank listen can hand
                    // control back to the same place (fresh turn vs. a pending
                    // agent question) and the loop can listen again.
                    val listeningFrom = _state.value
                    _state.value = CallState.LISTENING
                    val s = settingsRepository.load()
                    val language = currentLanguage()
                    val provider = s.sttProvider
                    val recording = beginCallRecording(
                        origin = VoiceOrigin.CALL_HANDS_FREE,
                        provider = provider,
                        model = s.sttApiModel,
                        language = s.sttLanguage.ifBlank { language.iso639 },
                        baseUrl = s.effectiveSttBaseUrl
                    )
                    val (capture, activeRecognizer) = synchronized(captureTransitionLock) {
                        callCapture to callRecognizerRecording
                    }
                    if (provider.isApiBased() && capture == null) {
                        // The store refused the recording (no space / read failure)
                        // and already published the reason. Don't open the mic to
                        // write audio nowhere.
                        if (handsFree && isActive()) {
                            _state.value = CallState.READY
                        }
                        return@launch
                    }
                    if (provider == AudioProvider.ANDROID &&
                        (recording == null || activeRecognizer?.id != recording.id)
                    ) {
                        // The store refused the recognizer session (or the call
                        // was cancelled while creating it). Surface the failure
                        // and leave LISTENING before opening SpeechRecognizer so
                        // the ownership guard cannot strand the call.
                        if (recording == null && voice.state(VoiceOrigin.CALL_HANDS_FREE).failure == null) {
                            voice.failWithoutRecording(
                                VoiceOrigin.CALL_HANDS_FREE,
                                SttFailures.of(SttFailureType.STORAGE, appContext.stringLookup())
                            )
                        }
                        if (handsFree && isActive()) {
                            _state.value = CallState.READY
                        }
                        return@launch
                    }
                    val outcome = sttEngine.listenForUtterance(
                        provider = provider,
                        model = s.sttApiModel,
                        language = language,
                        silenceTimeoutMs = if (provider == AudioProvider.ANDROID) {
                            ANDROID_SILENCE_MS
                        } else {
                            HANDS_FREE_SILENCE_MS
                        },
                        targetWav = capture?.file,
                        onUploadStart = {
                            markHandsFreeUploadStarted(listenJob, capture)
                        }
                    )
                    val stillOwned = synchronized(captureTransitionLock) {
                        val owned = listenJob?.isActive == true &&
                            handsFree &&
                            this@CallSessionController.isActive() &&
                            if (capture != null) {
                                callCapture?.recording?.id == capture.recording.id
                            } else {
                                recording != null && callRecognizerRecording?.id == recording.id
                            }
                        if (owned) {
                            if (capture != null && callCapture?.recording?.id == capture.recording.id) {
                                callCapture = null
                            }
                            if (capture == null && callRecognizerRecording?.id == recording?.id) {
                                callRecognizerRecording = null
                            }
                        }
                        owned
                    }
                    if (!stillOwned) return@launch
                    val text = outcome.text
                    if (text.isNotBlank()) {
                        capture?.let { voice.succeed(it.recording) }
                        recording?.takeIf { capture == null }?.let { voice.succeed(it) }
                        silentStrikes = 0
                        if (listeningFrom == CallState.WAITING_USER) {
                            // The agent is awaiting an answer: complete its gate in
                            // place without touching the running turn job.
                            val (turnToken, turnGen) = synchronized(captureTransitionLock) {
                                callToken to turnGeneration
                            }
                            finishTurn(text, expectedToken = turnToken, expectedTurnGen = turnGen)
                        } else {
                            // Fresh turn: run it in its own job so this loop stays
                            // free to re-listen if the agent asks a question.
                            questionGate = null // drop any stale gate from a timed out question
                            val jobToStart = synchronized(captureTransitionLock) {
                                if (!handsFree || !this@CallSessionController.isActive() || _state.value == CallState.ENDING) {
                                    null
                                } else {
                                    val turnToken = callToken
                                    val turnGen = ++turnGeneration
                                    currentTurnJob?.cancel()
                                    scope.launch(start = CoroutineStart.LAZY) {
                                        finishTurn(text, expectedToken = turnToken, expectedTurnGen = turnGen)
                                    }.also { currentTurnJob = it }
                                }
                            }
                            jobToStart?.start()
                        }
                    } else {
                        // Distinguish a real STT failure from plain silence. Only
                        // silence counts toward the auto-end strikes and stays
                        // quiet; a genuine failure keeps its audio, stays on the
                        // call window with Retry/Cancel, and stops the loop so the
                        // mic doesn't reopen over it.
                        val failure = outcome.failure
                        if (failure == null || isSilence(failure)) {
                            capture?.let { voice.cancel(it.recording.id) }
                            recording?.takeIf { capture == null }?.let { voice.cancel(it.id) }
                            silentStrikes++
                            _state.value = listeningFrom
                            if (silentStrikes >= HANDS_FREE_SILENT_STRIKES) {
                                endCall()
                                return@launch
                            }
                            continue
                        }
                        if (capture != null) {
                            voice.markCaptured(capture, 0L)
                            voice.fail(capture.recording, failure)
                        } else if (recording != null) {
                            voice.fail(recording, failure, sttEngine.lastPartialTranscript)
                        } else {
                            voice.failWithoutRecording(VoiceOrigin.CALL_HANDS_FREE, failure)
                        }
                        _state.value = CallState.READY
                        return@launch
                    }
                }
            } finally {
                synchronized(captureTransitionLock) {
                    if (handsFreeAutoListen === listenJob) {
                        handsFreeAutoListen = null
                    }
                }
            }
        }
    }

    /** Silence is a normal hands-free outcome, not a failure to show. */
    private fun isSilence(failure: SttFailure): Boolean =
        failure.type == SttFailureType.NO_SPEECH || failure.type == SttFailureType.NO_MATCH

    /**
     * Starts the durable recording for [origin]. API providers get a file to
     * write into; Android's recognizer gets a metadata-only entry because it
     * never hands over the audio it captured.
     */
    private fun beginCallRecording(
        origin: VoiceOrigin,
        provider: AudioProvider,
        model: String,
        language: String,
        baseUrl: String = ""
    ): VoiceRecording? {
        return if (provider == AudioProvider.ANDROID) {
            val carried = carryPartial
            carryPartial = ""
            voice.beginRecognizer(
                origin = origin,
                provider = provider,
                model = ANDROID_RECOGNIZER_MODEL,
                language = language,
                partialTranscript = carried
            )?.also { started ->
                if (origin == VoiceOrigin.CALL_HANDS_FREE) {
                    synchronized(captureTransitionLock) {
                        if (handsFree && isActive()) {
                            callRecognizerRecording = started
                        }
                    }
                }
            }
        } else {
            val capture = voice.beginCapture(
                origin = origin,
                provider = provider,
                model = model,
                language = language,
                contentType = if (origin == VoiceOrigin.CALL_HANDS_FREE) "audio/wav" else "audio/m4a",
                baseUrl = baseUrl
            ) ?: return null
            if (origin == VoiceOrigin.CALL_HANDS_FREE) {
                // The VAD writes the WAV itself; the capture is just its target.
                synchronized(captureTransitionLock) {
                    if (handsFree && isActive()) {
                        callCapture = capture
                    }
                }
                capture.recording
            } else {
                if (sttEngine.startRecording(capture.file)) {
                    synchronized(captureTransitionLock) {
                        callCapture = capture
                    }
                    capture.recording
                } else {
                    voice.fail(
                        capture.recording,
                        SttFailures.of(SttFailureType.AUDIO, appContext.stringLookup(), "recorder did not start")
                    )
                    null
                }
            }
        }
    }

    /**
     * Suspends until the agent is waiting for spoken input (call-started
     * announcement done, or a question pending) and the app's own TTS has
     * stopped. Returns false when the hands-free call has ended.
     */
    private suspend fun awaitHandsFreeInput(): Boolean {
        while (currentCoroutineContext().isActive && handsFree && this@CallSessionController.isActive()) {
            // WAITING_USER only counts as "waiting for spoken input" when a
            // question is actually pending. During a confirmation overlay the
            // user answers by tapping Allow/Deny — opening the mic and falling
            // through finishTurn's gate check would start a *second* agent turn
            // while the first is still suspended in awaitConfirmation.
            if (awaitingHandsFreeInput(_state.value, questionGate != null) &&
                !ttsEngine.isSpeaking.value &&
                !activeImportantSpeech
            ) {
                return true
            }
            delay(100)
        }
        return false
    }

    /**
     * Whether the hands-free loop should treat [state] as "awaiting spoken
     * input". [questionPending] is true only while [awaitQuestionAnswer] holds
     * its gate — a confirmation overlay is deliberately excluded.
     */
    internal fun awaitingHandsFreeInput(state: CallState, questionPending: Boolean): Boolean =
        state == CallState.READY || (state == CallState.WAITING_USER && questionPending)

    /**
     * Stop/interrupt the current turn. Cancels the agent, stops TTS/STT,
     * completes any pending question, and returns to [READY].
     * Mirrors the chat-mode Stop button (ChatViewModel.stopAgent()).
     */
    fun stopAgent() {
        val settledCapture: VoiceCapture?
        val settledRecognizer: VoiceRecording?
        val settledTranscriptionId: String?
        synchronized(captureTransitionLock) {
            if (!isActive() || _state.value == CallState.ENDING) return
            turnGeneration++
            speechGeneration++
            handsFreeAutoListen?.cancel()
            handsFreeAutoListen = null
            greetingJob?.cancel()
            greetingJob = null
            narrationJob?.cancel()
            narrationJob = null
            retrySpeechJob?.cancel()
            retrySpeechJob = null
            currentTurnJob?.cancel()
            currentTurnJob = null
            activeImportantSpeech = false
            settledCapture = callCapture
            settledRecognizer = callRecognizerRecording
            settledTranscriptionId = pendingCallTranscriptionId
            callCapture = null
            callRecognizerRecording = null
            pendingCallTranscriptionId = null
        }
        ttsEngine.stop()
        val s = settingsRepository.load()
        sttEngine.cancelListening(s.sttProvider, discardRecording = false)
        detachSettledCaptures(settledCapture, settledRecognizer)
        settledTranscriptionId?.let { id ->
            voice.detach(id, VoiceOrigin.CHAT)
        }
        questionGate?.complete("")
        questionGate = null
        pendingReply = null
        onActionRingColor(null)
        screenReadFlash.dismiss()
        _state.value = CallState.READY
    }

    /** When the current call started, for opt-in usage data. */
    private var callStartedAt = 0L
    private var callTrigger = com.gotcha.telemetry.CallTrigger.BALL

    /** One `voice_call` for opt-in usage data: how it started, how long, how many turns. Never what was said. */
    private fun trackCallEnd(ending: AgentEngine) {
        val s = settingsRepository.load()
        com.gotcha.telemetry.Telemetry.track(
            com.gotcha.telemetry.TelemetryEvents.voiceCall(
                trigger = callTrigger,
                lengthMs = android.os.SystemClock.elapsedRealtime() - callStartedAt,
                turns = ending.history.count { it.role == "user" },
                stt = speechKind(s.sttProvider),
                tts = speechKind(s.ttsProvider)
            )
        )
    }

    private fun speechKind(provider: com.gotcha.audio.AudioProvider) = when (provider) {
        com.gotcha.audio.AudioProvider.ANDROID -> com.gotcha.telemetry.SpeechKind.ANDROID
        com.gotcha.audio.AudioProvider.SAMOSA_AI -> com.gotcha.telemetry.SpeechKind.SAMOSA
        com.gotcha.audio.AudioProvider.API -> com.gotcha.telemetry.SpeechKind.API
        com.gotcha.audio.AudioProvider.NONE -> com.gotcha.telemetry.SpeechKind.NONE
    }

    /** End the call and delete its chat session + working directory. */
    fun endCall() {
        engine?.let { trackCallEnd(it) }
        val endingEngine: AgentEngine
        synchronized(captureTransitionLock) {
            callToken++
            turnGeneration++
            speechGeneration++
            handsFree = false
            handsFreeAutoListen?.cancel()
            handsFreeAutoListen = null
            autoEndOnReply = false
            activeImportantSpeech = false
            pendingCallTranscriptionId = null
            endingEngine = engine ?: return
            _state.value = CallState.ENDING
            callCapture = null
            callRecognizerRecording = null
        }
        greetingJob?.cancel()
        greetingJob = null
        narrationJob?.cancel()
        narrationJob = null
        retrySpeechJob?.cancel()
        retrySpeechJob = null
        loopJob?.cancel()
        loopJob = null
        currentTurnJob?.cancel()
        currentTurnJob = null
        ttsEngine.stop()
        _ttsFailure.value = null
        val s = settingsRepository.load()
        sttEngine.cancelListening(s.sttProvider, discardRecording = false)
        // Nothing may be deleted by ending a call. Every recording behind a
        // call failure (audio or a recognizer's partial text) moves to the
        // chat, which shows the same Retry/Cancel card; a failure with no
        // recording at all is only stale UI state and is cleared.
        handOffCallVoiceToChat(sttEngine.lastPartialTranscript)
        questionGate?.complete("")
        questionGate = null
        confirmationOverlay.dismiss()
        screenReadFlash.dismiss()
        foregroundControlIndicator.dismiss()
        engine = null

        val id = endingEngine.sessionId
        cleanupScope.launch {
            if (id != null) {
                callsRepo.deleteSession(id)
                try {
                    java.io.File(CALLS_WORKING_ROOT, id).deleteRecursively()
                } catch (_: Exception) { }
            }
            _transcript.value = emptyList()
            _statusLine.value = null
            pendingReply = null
            _state.value = CallState.IDLE
        }
    }

    // ---- Push-to-talk: called from the UI ----

    /**
     * Start the mic. User must tap [stopMic] to stop recording and send.
     * Works from [READY] (normal turn) or [WAITING_USER] (answering a question).
     * No-op during a hands-free wake-word call, which owns the mic.
     */
    fun startMic() {
        if (handsFree) return
        if (voice.state(VoiceOrigin.CALL_PTT).phase == VoiceInputPhase.TRANSCRIBING ||
            voice.state(VoiceOrigin.CALL_HANDS_FREE).phase == VoiceInputPhase.TRANSCRIBING
        ) {
            return
        }
        // A failed recording is waiting on Retry/Cancel; opening a second mic
        // would leave the first one stranded with no card. A failure with no
        // recording behind it is only stale UI state and must not block the mic.
        val pending = currentVoiceFailure()
        if (pending != null) {
            if (pending.recordingId.isNotBlank()) return
            clearBlankCallFailures()
        }
        val current = _state.value
        if (current != CallState.READY && current != CallState.WAITING_USER) return
        val s = settingsRepository.load()
        sttEngine.configureApi(s.effectiveSttBaseUrl, s.effectiveSttApiKey)
        sttEngine.configureAndroid(s.androidSttService, s.androidSttOnDeviceOnly)
        val language = currentLanguage()
        if (s.sttProvider == AudioProvider.ANDROID) {
            val recording = voice.beginRecognizer(
                VoiceOrigin.CALL_PTT,
                AudioProvider.ANDROID,
                ANDROID_RECOGNIZER_MODEL,
                language.bcp47
            )
            callRecognizerRecording = recording
            val started = sttEngine.startAndroidListening(language) { failure ->
                // A failure no retry fixes: say so now and hand the mic back.
                if (_state.value == CallState.LISTENING) {
                    _state.value = CallState.READY
                }
                if (callRecognizerRecording?.id == recording?.id) callRecognizerRecording = null
                publishCallFailure(recording, failure)
            }
            if (started) {
                _state.value = CallState.LISTENING
            } else {
                publishCallFailure(
                    recording,
                    sttEngine.androidFailure ?: SttFailures.of(SttFailureType.CONFIG, appContext.stringLookup())
                )
            }
            return
        }
        if (s.sttProvider.isApiBased()) {
            val recording = beginCallRecording(
                origin = VoiceOrigin.CALL_PTT,
                provider = s.sttProvider,
                model = s.sttApiModel,
                language = s.sttLanguage.ifBlank { language.iso639 },
                baseUrl = s.effectiveSttBaseUrl
            )
            if (recording != null && callCapture != null) {
                _state.value = CallState.LISTENING
            } else if (recording == null && voice.state(VoiceOrigin.CALL_PTT).failure == null) {
                onMicStartFailed()
            }
            return
        }
        // The recognizer refused to start (busy, MediaRecorder failure,
        // provider unavailable). Tell the user instead of swallowing the tap;
        // the state stays put so another tap can retry.
        onMicStartFailed()
    }

    /**
     * Failure path for a mic tap: surface a message and leave the state
     * untouched (still [READY] / [WAITING_USER]) so the user can tap again.
     */
    internal fun onMicStartFailed() {
        voice.failWithoutRecording(
            VoiceOrigin.CALL_PTT,
            SttFailure(
                type = SttFailureType.AUDIO,
                message = appContext.getString(R.string.call_error_mic_start)
            )
        )
    }

    /**
     * True while the ball panel is dictating through the shared [SttEngine].
     * Starting a call on top of it would cut the panel off mid-recording; the
     * panel's own [VoiceInputController] state is the single source of truth,
     * so both the ball button and the wake word hit the same check.
     */
    private fun panelOwnsMic(): Boolean =
        voice.state(VoiceOrigin.BALL_PANEL).phase == VoiceInputPhase.RECORDING

    /**
     * Clears call-origin errors that have no recording behind them (the mic
     * refused to open, the store was full). Nothing is deleted; these entries
     * never had audio.
     */
    private fun clearBlankCallFailures() {
        listOf(VoiceOrigin.CALL_PTT, VoiceOrigin.CALL_HANDS_FREE).forEach { origin ->
            val state = voice.states.value[origin] ?: return@forEach
            if (state.failure != null && state.recordingId.isNullOrBlank()) {
                voice.clearOrigin(origin)
            }
        }
    }

    /**
     * Atomically verifies that the hands-free listen job still owns [capture]
     * and transitions the call into `THINKING` / `TRANSCRIBING`, so a callback
     * arriving from `Dispatchers.IO` cannot resurrect `TRANSCRIBING` after
     * [endCall] or [stopAgent] cancels and hands off the recording.
     */
    internal fun markHandsFreeUploadStarted(listenJob: Job?, capture: VoiceCapture?) {
        if (capture == null) return
        synchronized(captureTransitionLock) {
            if (listenJob?.isActive != true ||
                callCapture?.recording?.id != capture.recording.id ||
                !handsFree ||
                !isActive()
            ) {
                return
            }
            _state.value = CallState.THINKING
            voice.markTranscribing(capture.recording)
        }
    }

    /**
     * Interrupting the agent is not Cancel: stop the mic and hand whatever was
     * being recorded to the chat, where it can be transcribed, retried or
     * explicitly discarded.
     */
    private fun detachSettledCaptures(settledCapture: VoiceCapture?, settledRecognizer: VoiceRecording?) {
        settledCapture?.let { capture ->
            if (voice.detach(capture.recording.id, VoiceOrigin.CHAT) == null) {
                voice.clearOrigin(capture.recording.origin)
            }
        }
        settledRecognizer?.let { recording ->
            if (voice.detach(recording.id, VoiceOrigin.CHAT, sttEngine.lastPartialTranscript) == null) {
                voice.clearOrigin(recording.origin)
            }
        }
    }

    /**
     * Moves every call-origin recording (in flight, unsent or failed, audio or
     * recognizer partial) to the chat. A blank recording id is stale UI state:
     * cleared, never a deletion. Ending a call is not Cancel.
     */
    private fun handOffCallVoiceToChat(partial: String) {
        listOf(VoiceOrigin.CALL_PTT, VoiceOrigin.CALL_HANDS_FREE).forEach { origin ->
            val state = voice.states.value[origin] ?: return@forEach
            val id = state.recordingId
            if (id.isNullOrBlank()) {
                if (state.failure != null) voice.clearOrigin(origin)
            } else if (voice.detach(id, VoiceOrigin.CHAT, partial) == null) {
                voice.clearOrigin(origin)
            }
        }
    }

    /** Publishes a mic failure for [recording], keeping whatever partial text exists. */
    private fun publishCallFailure(recording: VoiceRecording?, failure: SttFailure) {
        if (recording != null) {
            voice.fail(recording, failure, sttEngine.lastPartialTranscript)
        } else {
            voice.failWithoutRecording(VoiceOrigin.CALL_PTT, failure)
        }
        callRecognizerRecording = null
    }

    /** Stop the mic and send the recording for transcription + agent processing. */
    fun stopMic() {
        if (handsFree) return
        if (_state.value != CallState.LISTENING) return
        val s = settingsRepository.load()
        val provider = s.sttProvider
        if (provider == AudioProvider.ANDROID) {
            val recording = callRecognizerRecording
            callRecognizerRecording = null
            recording?.let { voice.markTranscribing(it) }
            val jobToStart = synchronized(captureTransitionLock) {
                currentTurnJob?.cancel()
                val token = callToken
                val turnGen = ++turnGeneration
                scope.launch(start = CoroutineStart.LAZY) {
                    _state.value = CallState.THINKING
                    try {
                        val result = sttEngine.stopAndroidListeningResult()
                        if (!isTurnOwned(token, turnGen, requireActive = true)) {
                            if (recording != null && voice.state(recording.origin).let {
                                    it.recordingId == recording.id && it.phase == VoiceInputPhase.TRANSCRIBING
                                }
                            ) {
                                if (voice.detach(recording.id, VoiceOrigin.CHAT, sttEngine.lastPartialTranscript) == null) {
                                    voice.clearOrigin(recording.origin)
                                }
                            }
                            return@launch
                        }
                        if (result.text.isBlank()) {
                            _state.value = CallState.READY
                            publishCallFailure(
                                recording,
                                result.failure ?: SttFailures.of(SttFailureType.NO_SPEECH, appContext.stringLookup())
                            )
                            return@launch
                        }
                        recording?.let { voice.succeed(it) }
                        finishTurn(result.text, expectedToken = token, expectedTurnGen = turnGen)
                    } catch (e: CancellationException) {
                        if (recording != null && voice.state(recording.origin).let {
                                it.recordingId == recording.id && it.phase == VoiceInputPhase.TRANSCRIBING
                            }
                        ) {
                            if (voice.detach(recording.id, VoiceOrigin.CHAT, sttEngine.lastPartialTranscript) == null) {
                                voice.clearOrigin(recording.origin)
                            }
                        }
                        throw e
                    }
                }.also { currentTurnJob = it }
            }
            jobToStart.start()
            return
        }
        val capture = callCapture ?: return
        callCapture = null
        voice.markTranscribing(capture.recording)
        val jobToStart = synchronized(captureTransitionLock) {
            currentTurnJob?.cancel()
            val token = callToken
            val turnGen = ++turnGeneration
            scope.launch(start = CoroutineStart.LAZY) {
                _state.value = CallState.THINKING
                try {
                    sttEngine.configureApi(s.effectiveSttBaseUrl, s.effectiveSttApiKey)
                    val stop = sttEngine.stopRecording()
                    if (!stop.hasAudio) {
                        if (isTurnOwned(token, turnGen, requireActive = true)) {
                            _state.value = CallState.READY
                        }
                        voice.fail(
                            capture.recording,
                            SttFailures.fromEmptyStop(stop, appContext.stringLookup())
                        )
                        return@launch
                    }
                    val recording = voice.markCaptured(capture, stop.durationMs, nextPhase = VoiceInputPhase.TRANSCRIBING)
                    val stillOwned = synchronized(captureTransitionLock) {
                        if (token == callToken && turnGen == turnGeneration && isActive() && _state.value != CallState.ENDING) {
                            pendingCallTranscriptionId = recording.id
                            true
                        } else {
                            false
                        }
                    }
                    if (!stillOwned) {
                        if (voice.detach(recording.id, VoiceOrigin.CHAT) == null) {
                            voice.clearOrigin(recording.origin)
                        }
                        return@launch
                    }
                    voice.transcribe(
                        recording = recording,
                        transcriber = { file ->
                            if (!isTurnOwned(token, turnGen, requireActive = true)) {
                                throw CancellationException("Turn no longer active")
                            }
                            sttEngine.transcribeApi(
                                audioFile = file,
                                model = recording.model.ifBlank { s.sttApiModel },
                                language = recording.language,
                                contentType = recording.contentType
                            )
                        },
                        onResult = { result ->
                            if (result.isFailure) {
                                synchronized(captureTransitionLock) {
                                    if (pendingCallTranscriptionId == recording.id) {
                                        pendingCallTranscriptionId = null
                                    }
                                    if (token == callToken &&
                                        turnGen == turnGeneration &&
                                        isActive() &&
                                        _state.value != CallState.ENDING
                                    ) {
                                        _state.value = CallState.READY
                                    }
                                }
                            }
                        },
                        onDeliver = { text, ack ->
                            val turnJob = synchronized(captureTransitionLock) {
                                if (pendingCallTranscriptionId == recording.id) {
                                    pendingCallTranscriptionId = null
                                }
                                if (token == callToken &&
                                    turnGen == turnGeneration &&
                                    isActive() &&
                                    _state.value != CallState.ENDING
                                ) {
                                    currentTurnJob?.cancel()
                                    scope.launch(start = CoroutineStart.LAZY) {
                                        finishTurn(text, expectedToken = token, expectedTurnGen = turnGen)
                                    }.also { currentTurnJob = it }
                                } else {
                                    null
                                }
                            }
                            if (turnJob != null) {
                                ack(true)
                                turnJob.start()
                            } else {
                                ack(false)
                            }
                        }
                    )
                } catch (e: CancellationException) {
                    if (voice.state(capture.recording.origin).let {
                            it.recordingId == capture.recording.id && it.phase == VoiceInputPhase.TRANSCRIBING
                        }
                    ) {
                        if (voice.detach(capture.recording.id, VoiceOrigin.CHAT) == null) {
                            voice.clearOrigin(capture.recording.origin)
                        }
                    }
                    throw e
                }
            }.also { currentTurnJob = it }
        }
        jobToStart.start()
    }

    /**
     * Retry the failed recording's SAME file. A recognizer session has no file,
     * so it retries by listening again.
     */
    fun retryVoiceTranscription() {
        val failure = currentVoiceFailure() ?: return
        if (!failure.canRetry || failure.requiresReRecord) {
            // The recognizer keeps no audio, so this is a re-record. Carry what
            // it already heard into the new attempt instead of dropping it.
            carryPartial = failure.partialTranscript
            if (failure.recordingId.isNotBlank()) voice.cancel(failure.recordingId)
            if (failure.origin == VoiceOrigin.CALL_HANDS_FREE) {
                if (handsFree) startHandsFreeAutoListen()
            } else {
                startMic()
            }
            return
        }
        val (token, turnGen) = synchronized(captureTransitionLock) {
            if (_state.value == CallState.ENDING) return
            val nextGen = ++turnGeneration
            pendingCallTranscriptionId = failure.recordingId
            callToken to nextGen
        }
        val started = voice.retry(
            failure.recordingId,
            onResult = { result ->
                if (result.isFailure) {
                    synchronized(captureTransitionLock) {
                        if (pendingCallTranscriptionId == failure.recordingId) {
                            pendingCallTranscriptionId = null
                        }
                    }
                }
            },
            onDeliver = { text, ack ->
                val turnJob = synchronized(captureTransitionLock) {
                    if (pendingCallTranscriptionId == failure.recordingId) {
                        pendingCallTranscriptionId = null
                    }
                    if (token == callToken &&
                        turnGen == turnGeneration &&
                        _state.value != CallState.ENDING
                    ) {
                        currentTurnJob?.cancel()
                        scope.launch(start = CoroutineStart.LAZY) {
                            finishTurn(text, expectedToken = token, expectedTurnGen = turnGen)
                            // A hands-free call has no mic button: once the recovered
                            // turn is answered, the loop must listen again by itself.
                            if (handsFree && isCallCurrent(token) && turnGen == turnGeneration) {
                                startHandsFreeAutoListen()
                            }
                        }.also { currentTurnJob = it }
                    } else {
                        null
                    }
                }
                if (turnJob != null) {
                    ack(true)
                    turnJob.start()
                } else {
                    ack(false)
                }
            }
        )
        if (!started) {
            synchronized(captureTransitionLock) {
                if (pendingCallTranscriptionId == failure.recordingId) {
                    pendingCallTranscriptionId = null
                }
            }
        }
    }

    /**
     * Hand-off for the text a recognizer did manage to hear. Using it is the
     * confirmation that the recording is no longer needed, exactly like the
     * chat's Use the partial text.
     */
    fun usePartialVoiceTranscript() {
        val failure = currentVoiceFailure() ?: return
        val partial = failure.partialTranscript
        if (partial.isBlank()) return
        if (failure.recordingId.isNotBlank()) {
            voice.cancel(failure.recordingId)
        } else {
            voice.clearOrigin(failure.origin)
        }
        val jobToStart = synchronized(captureTransitionLock) {
            if (_state.value == CallState.ENDING) return
            val token = callToken
            val turnGen = ++turnGeneration
            currentTurnJob?.cancel()
            scope.launch(start = CoroutineStart.LAZY) {
                finishTurn(partial, expectedToken = token, expectedTurnGen = turnGen)
            }.also { currentTurnJob = it }
        }
        jobToStart.start()
    }

    /** The only action that deletes a failed recording. */
    fun cancelVoiceFailure() {
        val failure = currentVoiceFailure() ?: return
        if (failure.recordingId.isNotBlank()) {
            voice.cancel(failure.recordingId)
        } else {
            voice.cancel(null, failure.origin)
        }
        if (handsFree && isActive()) startHandsFreeAutoListen()
    }

    /** Retry speaking the last failed reply/prompt in the call window. */
    fun retryTts() {
        val failure = _ttsFailure.value ?: return
        if (!failure.canRetry || !isActive()) return
        _ttsFailure.value = null
        retrySpeechJob?.cancel()
        narrationJob?.cancel()
        narrationJob = null
        val token = callToken
        val speechGen = speechGeneration
        val language = currentLanguage()
        retrySpeechJob = scope.launch {
            val previousState = _state.value
            if (previousState == CallState.READY || previousState == CallState.WAITING_USER) {
                _state.value = CallState.SPEAKING
            }
            try {
                when (val result = speakImportant(failure.text, language, token, speechGen)) {
                    is TtsResult.Success -> if (isCallCurrent(token) && speechGen == speechGeneration) {
                        triggerEndVibration()
                    }
                    is TtsResult.Cancelled -> Unit
                    is TtsResult.Failure -> if (isCallCurrent(token) && speechGen == speechGeneration) {
                        reportSpeechFailure(result.failure, isReply = true, failedText = failure.text)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (isCallCurrent(token) && speechGen == speechGeneration && _state.value == CallState.SPEAKING) {
                    _state.value = previousState.takeIf { it == CallState.WAITING_USER } ?: CallState.READY
                }
                retrySpeechJob = null
            }
        }
    }

    /** Dismiss the sticky call TTS failure card. */
    fun dismissTtsFailure() {
        _ttsFailure.value = null
    }

    /**
     * The shared turn body: clean the transcript, record it, answer an
     * in-flight agent question or run a full agent turn, speak the reply, and
     * apply the auto-end rule. Used by both push-to-talk ([stopMic]) and the
     * hands-free loop so the two flows behave identically after transcription.
     */
    private suspend fun finishTurn(
        text: String,
        expectedToken: Long = callToken,
        expectedTurnGen: Long = turnGeneration
    ) {
        if (!isTurnOwned(expectedToken, expectedTurnGen, requireActive = false)) return
        val s = settingsRepository.load()
        val language = s.effectiveVoiceLanguage
        val token = expectedToken
        _state.value = CallState.THINKING

        // API STT (Whisper-class) output is already punctuated and cased —
        // cleanText is redundant there and would cost an extra LLM round-trip.
        val cleanedText = if (s.sttProvider == AudioProvider.ANDROID) {
            val llmClient = buildClient()
            val navModel = s.navigatorModel.ifEmpty { s.model }
            llmClient?.cleanText(text, navModel, language) ?: text
        } else {
            text
        }
        if (!isTurnOwned(token, expectedTurnGen, requireActive = false)) return

        addTranscript(MessageKind.USER, cleanedText)

        // Answering an agent question?
        questionGate?.let { gate ->
            questionGate = null
            gate.complete(cleanedText)
            return
        }

        // Normal turn
        val eng = engine ?: run {
            if (isCallCurrent(token) && expectedTurnGen == turnGeneration) _state.value = CallState.READY
            return
        }
        eng.history += buildTurnMessage(cleanedText)
        pendingReply = null

        // Narrate start-of-turn to give the user immediate feedback
        narrate(pickTurnStartPhrase(language), language)
        onActionRingColor(Category.FOREGROUND.ringColorArgb)

        var endedCall = false
        try {
            try {
                eng.run(AgentMode.OPERATOR)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = friendlyAgentError(e, appContext.stringLookup())
                reportError(msg)
                pendingReply = msg
            }

            val reply = pendingReply ?: return
            if (!isCallCurrent(token) || expectedTurnGen != turnGeneration) return
            _state.value = CallState.SPEAKING
            when (val result = speakImportant(reply, language, token)) {
                is TtsResult.Success -> {
                    if (!isCallCurrent(token) || expectedTurnGen != turnGeneration) return
                    _ttsFailure.value = null
                    triggerEndVibration()
                    if (autoEndOnReply) {
                        endedCall = true
                        endCall()
                    }
                }
                is TtsResult.Cancelled -> Unit
                is TtsResult.Failure -> {
                    if (!isCallCurrent(token) || expectedTurnGen != turnGeneration) return
                    val preserveHandsFreeFailure = autoEndOnReply
                    if (preserveHandsFreeFailure) {
                        // Never auto-close a wake-word call when the reply went
                        // unread: keep the transcript + Retry card open and pause
                        // auto-listen so the mic doesn't immediately reopen.
                        autoEndOnReply = false
                        handsFree = false
                        handsFreeAutoListen?.cancel()
                        handsFreeAutoListen = null
                    }
                    reportSpeechFailure(
                        result.failure,
                        isReply = true,
                        failedText = reply,
                        includeUnreadReply = preserveHandsFreeFailure
                    )
                }
            }
        } finally {
            onActionRingColor(null)
            if (!endedCall && isCallCurrent(token) && expectedTurnGen == turnGeneration &&
                (_state.value == CallState.THINKING || _state.value == CallState.SPEAKING)
            ) {
                _state.value = CallState.READY
            }
        }
    }

    /**
     * Builds the user turn: current screen (screenshot + on-screen text via
     * the accessibility service, chrome hidden during capture) + what was said.
     */
    private suspend fun buildTurnMessage(text: String): ChatMessage {
        var screenshot: String? = null
        var screenText: String? = null
        var blankScreen = false
        val captureAvailable = ScreenSnapshot.isAvailable()
        if (captureAvailable) {
            onCaptureChrome(true)
            delay(CAPTURE_SETTLE_MS)
            screenshot = ScreenSnapshot.captureScreenBase64()
            if (screenshot != null && ScreenSnapshot.isMostlyBlack(screenshot)) {
                // A blank/off screen (common during wake-word calls) is pure
                // noise for the model — never inject a black frame.
                screenshot = null
                blankScreen = true
            }
            screenText = ScreenSnapshot.captureScreenText()
            onCaptureChrome(false)
            // The model reads the screen from this per-turn capture on every
            // voice turn and usually answers without calling the read_screen
            // tool, so this — not the engine's inject path — is the screen read
            // the user actually sees. Flash the same "screen was read" pulse.
            onScreenReadDone()
        }
        val userText = buildString {
            append(screenContextNote(captureAvailable, screenText, blankScreen))
            append("User said (voice call — reply briefly, it will be read aloud): ")
            append(text)
        }
        return if (screenshot != null) {
            visionUserMessage(userText, screenshot, "jpeg")
        } else {
            ChatMessage(role = "user", content = JsonPrimitive(userText))
        }
    }

    /**
     * The screen-context prefix for a voice-call user turn. When the Gotcha
     * accessibility service is off there is nothing to capture, so the model is
     * told to ask the user to enable it rather than guessing at the screen.
     */
    internal fun screenContextNote(
        captureAvailable: Boolean,
        screenText: String?,
        blankScreen: Boolean
    ): String = when {
        !screenText.isNullOrBlank() -> "Current screen text:\n$screenText\n\n"
        blankScreen -> "(The screen was blank or off — no screenshot was sent.)\n\n"
        !captureAvailable -> {
            "(I could not see your screen — the Gotcha accessibility " +
                "service is turned off. Ask the user to enable it in Android Settings → " +
                "Accessibility → Gotcha.)\n\n"
        }
        else -> "(The current screen could not be captured this turn.)\n\n"
    }

    // ---- AgentEvents (engine → call UI) ----

    override fun onUi(
        kind: MessageKind,
        text: String,
        imageBase64: String?,
        subAgentSteps: List<String>,
        reasoningContent: String?
    ) {
        val display = if (kind == MessageKind.TOOL && text.length > TOOL_TEXT_LIMIT) {
            text.take(TOOL_TEXT_LIMIT) + "…"
        } else {
            text
        }
        addTranscript(kind, display)
        // Errors the engine reports internally (LLM failures) would otherwise
        // be silent in a voice-first UI — speak them, but also surface them
        // visually (dialog) and haptically since the user may not be listening.
        if (kind == MessageKind.ERROR) {
            onError(text)
            triggerErrorVibration()
            if (pendingReply == null) {
                pendingReply = text
            }
        }
    }

    override fun onActivity(activity: String?) {
        _statusLine.value = activity
        if (_state.value != CallState.THINKING) return
        val toolName = activity?.removePrefix("Running:")?.removeSuffix("…")?.trim()
        if (toolName != null && toolName != "Thinking") {
            val category = ToolCategories.classify(toolName)
            onActionRingColor(category.ringColorArgb)
            if (category.isNarratable && canNarrate(category)) {
                val msg = category.narration ?: return
                narrate(msg)
                lastNarrationTimeMs = System.currentTimeMillis()
                lastNarratedCategory = category
            }
        }
    }

    override fun onTokenCount(totalTokens: Int) {
        // No context meter in the call window.
    }

    override fun onAssistantReply(text: String) {
        pendingReply = text // the loop speaks it after engine.run returns
    }

    override fun onSubAgentUpdate(running: String?, currentAction: String?) {
        _statusLine.value = running?.let { r ->
            if (currentAction.isNullOrBlank()) r else "$r — $currentAction"
        }
        // Narration for sub-agent steps (throttled, category-based)
        if (running != null && _state.value == CallState.THINKING) {
            val inferredTool = currentAction?.substringBefore("(")?.trim() ?: running
            val category = ToolCategories.classify(inferredTool)
            onActionRingColor(category.ringColorArgb)
            if (category.isNarratable && canNarrate(category) && !currentAction.isNullOrBlank()) {
                narrate(currentAction.take(60))
                lastNarrationTimeMs = System.currentTimeMillis()
                lastNarratedCategory = category
            }
        }
    }

    override fun onPermissionRequest(marker: String) {
        reportError(appContext.getString(R.string.call_error_permission))
    }

    /**
     * Same answer for a runtime permission: the system dialog needs a foreground
     * Activity, and this host is a call. Says so, and tells the engine it was
     * not granted so the turn continues instead of stalling behind a prompt that
     * will never appear.
     */
    override suspend fun awaitPermissionGrant(permission: String): Boolean {
        onPermissionRequest(permission)
        return false
    }

    override fun onScreenCaptureChrome(hide: Boolean) {
        // Never capture the pulse: drop any stale window before a capture starts.
        if (hide) screenReadFlash.dismiss()
        foregroundControlIndicator.setCaptureHidden(hide)
        onCaptureChrome(hide)
    }

    override fun onScreenReadDone() {
        // Only flash during an active agent turn; the engine only runs in this
        // host's THINKING state.
        if (_state.value == CallState.THINKING) screenReadFlash.pulse()
    }

    /** The agent asked a question: display and open answer gate even if TTS fails. */
    override suspend fun awaitQuestionAnswer(question: PendingQuestion): String {
        val token = callToken
        _state.value = CallState.WAITING_USER
        val prompt = buildString {
            append(question.question)
            if (question.options.isNotEmpty()) {
                append(" Options: ")
                append(question.options.joinToString(", "))
            }
        }
        addTranscript(MessageKind.ASSISTANT, prompt)
        val gate = CompletableDeferred<String>()
        questionGate = gate
        return try {
            when (val result = speakImportant(prompt, currentLanguage(), token)) {
                is TtsResult.Success -> Unit
                is TtsResult.Cancelled -> Unit
                is TtsResult.Failure -> if (isCallCurrent(token)) {
                    reportSpeechFailure(result.failure, isReply = false, failedText = prompt)
                }
            }
            val answer = withTimeoutOrNull(QUESTION_TIMEOUT_MS) { gate.await() } ?: ""
            if (answer.isNotBlank()) addTranscript(MessageKind.USER, answer)
            answer
        } finally {
            if (questionGate === gate) questionGate = null
            // Stay in THINKING while the agent processes the answer so the
            // hands-free loop doesn't reopen the mic prematurely.
            if (isCallCurrent(token)) _state.value = CallState.THINKING
        }
    }

    /**
     * Show a visual confirmation overlay over all apps for destructive actions.
     * Denies on timeout after 90 seconds.
     */
    override suspend fun awaitConfirmation(toolNames: List<String>, description: String): Boolean =
        askOverScreen(appContext.getString(R.string.call_confirmation_needed, description), description)

    /**
     * The once-per-request ask before Gotcha controls another app (issue #98).
     * A call sits over other apps, so it is asked the way confirmations are:
     * spoken, and drawn over the screen. Denies on timeout.
     */
    override suspend fun awaitForegroundControl(request: ForegroundControlRequest): Boolean =
        askOverScreen(
            transcript = "${request.title(appContext.stringLookup())} ${request.promptText(appContext.stringLookup())}",
            summary = request.promptText(appContext.stringLookup()),
            title = request.title(appContext.stringLookup()),
            allowLabel = appContext.getString(ForegroundControlRequest.ALLOW_LABEL),
            denyLabel = appContext.getString(ForegroundControlRequest.DENY_LABEL)
        )

    /** Shows Allow/Deny overlay immediately and speaks the prompt without blocking user interaction. */
    private suspend fun askOverScreen(
        transcript: String,
        summary: String,
        title: String = appContext.getString(R.string.confirmation_title),
        allowLabel: String = appContext.getString(R.string.action_allow),
        denyLabel: String = appContext.getString(R.string.action_deny)
    ): Boolean {
        val token = callToken
        _state.value = CallState.WAITING_USER
        addTranscript(MessageKind.ASSISTANT, transcript)
        val language = currentLanguage()
        val gate = CompletableDeferred<Boolean>()
        confirmationOverlay.show(
            summary = summary,
            onAllow = { gate.complete(true) },
            onDeny = { gate.complete(false) },
            title = title,
            allowLabel = allowLabel,
            denyLabel = denyLabel
        )
        val speechJob = scope.launch {
            when (val result = speakImportant(SpokenPhrases.confirmationNeeded(language), language, token)) {
                is TtsResult.Success -> Unit
                is TtsResult.Cancelled -> Unit
                is TtsResult.Failure -> if (isCallCurrent(token)) {
                    reportSpeechFailure(result.failure, isReply = false)
                }
            }
        }
        return try {
            withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { gate.await() } ?: false
        } finally {
            speechJob.cancel()
            // Request-scoped cancellation unwinds the confirmation prompt itself;
            // never call global ttsEngine.stop() or closing/timing out the overlay
            // will kill active panel speech.
            confirmationOverlay.dismiss()
            if (isCallCurrent(token)) _state.value = CallState.THINKING
        }
    }

    override fun onForegroundControlChanged(active: Boolean, appLabel: String?) {
        if (active) {
            foregroundControlIndicator.showControlling(
                ForegroundControlRequest.controllingMessage(appLabel, appContext.stringLookup())
            )
        } else {
            addTranscript(MessageKind.ASSISTANT, appContext.getString(ForegroundControlRequest.DONE_MESSAGE))
            foregroundControlIndicator.showDone(appContext.getString(ForegroundControlRequest.DONE_MESSAGE))
        }
    }

    // ---- Helpers ----

    private fun addTranscript(kind: MessageKind, text: String) {
        _transcript.value = _transcript.value + CallTranscriptItem(nextTranscriptId++, kind, text)
    }

    /** The language this call is spoken and heard in — see `Settings.effectiveVoiceLanguage`. */
    private fun currentLanguage(): Language =
        settingsRepository.load().effectiveVoiceLanguage

    private fun isCallCurrent(token: Long): Boolean = token == callToken && isActive()

    private fun isTurnOwned(token: Long, turnGen: Long, requireActive: Boolean): Boolean =
        synchronized(captureTransitionLock) {
            token == callToken &&
                turnGen == turnGeneration &&
                _state.value != CallState.ENDING &&
                (!requireActive || isActive())
        }

    /**
     * Report a failed speech attempt with its real cause. A missing Android voice
     * is deduped once per call; reply failures also populate the sticky
     * [ttsFailure] card so the user can retry speaking the reply.
     */
    private fun reportSpeechFailure(
        failure: TtsFailure,
        isReply: Boolean,
        failedText: String? = null,
        includeUnreadReply: Boolean = false
    ) {
        if (failure.type == TtsFailureType.VOICE_MISSING && failure.missingLanguage != null) {
            if (voiceMissingReported && !isReply) return
            voiceMissingReported = true
        }
        val notice = if (includeUnreadReply && !failedText.isNullOrBlank()) {
            appContext.getString(R.string.tts_reply_unread_notice, failure.message, failedText)
        } else {
            failure.message
        }
        if (isReply && !failedText.isNullOrBlank()) {
            _ttsFailure.value = TtsFailureUi(
                message = failure.message,
                text = failedText,
                type = failure.type,
                canRetry = failure.type != TtsFailureType.EMPTY_TEXT,
                showSettings = failure.type.openSettingsSuggested,
                missingLanguage = failure.missingLanguage,
                attemptId = ++ttsFailureAttemptId
            )
        }
        reportError(notice)
    }

    /** Surface an error the same way everywhere: transcript entry + dialog + haptic. */
    private fun reportError(message: String) {
        addTranscript(MessageKind.ERROR, message)
        onError(message)
        triggerErrorVibration()
    }

    /**
     * Speak high-priority call audio (greeting, reply, question, confirmation),
     * preempting any auxiliary narration and enforcing a bounded timeout.
     */
    private suspend fun speakImportant(
        text: String,
        language: Language,
        token: Long,
        speechGen: Long = speechGeneration
    ): TtsResult {
        if (!isSpeechOwned(token, speechGen)) return TtsResult.Cancelled
        narrationJob?.cancel()
        narrationJob = null
        activeImportantSpeech = true
        val timeoutMs = (replySpeechTimeoutBaseMs + text.length * replySpeechTimeoutPerCharMs)
            .coerceIn(shortSpeechTimeoutMs, replySpeechTimeoutMaxMs)
        return try {
            val bounded = withTimeoutOrNull(timeoutMs) {
                speakTextResult(text, language, token, speechGen)
            }
            bounded ?: run {
                // Coroutine cancellation from withTimeoutOrNull already cleans up
                // this call's own TtsEngine request (if it ever claimed one); never
                // call global stop() here or a timeout during discovery kills panel speech.
                TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.TIMEOUT,
                        appContext.stringLookup(),
                        detail = "call speech timeout after ${timeoutMs}ms",
                        messageOverride = appContext.getString(R.string.tts_error_callback_timeout)
                    )
                )
            }
        } finally {
            activeImportantSpeech = false
        }
    }

    private fun isSpeechOwned(token: Long, speechGen: Long): Boolean =
        isCallCurrent(token) && speechGen == speechGeneration

    /** Speak with the configured TTS provider and return its structured [TtsResult]. */
    private suspend fun speakTextResult(
        text: String,
        language: Language,
        token: Long? = null,
        speechGen: Long? = null
    ): TtsResult {
        fun stillOwned(): Boolean =
            (token == null || isCallCurrent(token)) && (speechGen == null || speechGen == speechGeneration)
        if (!stillOwned()) return TtsResult.Cancelled
        val s = settingsRepository.load()
        if (s.ttsProvider == AudioProvider.NONE) {
            return TtsResult.Failure(
                TtsFailures.of(TtsFailureType.DISABLED, appContext.stringLookup(), provider = AudioProvider.NONE)
            )
        }
        ttsEngine.configureApi(s.effectiveTtsBaseUrl, s.effectiveTtsApiKey, s.ttsProvider)
        val voice = if (s.ttsProvider.isApiBased()) {
            s.ttsVoice.ifBlank {
                if (ttsEngine.apiTtsModels.isEmpty()) {
                    try {
                        ttsEngine.refreshApiModelsResult()
                    } catch (e: CancellationException) {
                        throw e
                    }
                    currentCoroutineContext().ensureActive()
                    // Stop/End may have fired while model discovery suspended, before
                    // TtsEngine claimed a request. Never start speaking afterward.
                    if (!stillOwned()) return TtsResult.Cancelled
                }
                ttsEngine.apiTtsModels.firstOrNull { it.id == s.ttsApiModel }?.defaultVoiceFor(language) ?: "af_heart"
            }
        } else {
            ""
        }
        if (!stillOwned()) return TtsResult.Cancelled
        return ttsEngine.speakResult(
            text = text,
            provider = s.ttsProvider,
            apiModel = s.ttsApiModel,
            voice = voice,
            language = language,
            androidEngine = s.androidTtsEngine,
            androidVoice = s.androidTtsVoice
        )
    }

    /**
     * Null when [provider]/[baseUrl]/[model] can actually be used for a call;
     * otherwise a user-facing reason. A call is voice-first end to end, so an
     * unconfigured or broken STT/TTS setup must block it before it starts
     * rather than surface only once the user is already mid-call.
     */
    private fun audioConfigError(label: String, provider: AudioProvider, baseUrl: String, model: String): String? =
        when (provider) {
            AudioProvider.NONE -> appContext.getString(R.string.call_audio_not_configured, label)
            AudioProvider.SAMOSA_AI -> when {
                baseUrl.isBlank() ->
                    appContext.getString(R.string.call_audio_samosa_not_configured, label)
                model.isBlank() ->
                    appContext.getString(R.string.call_audio_model_missing, label)
                else -> null
            }
            AudioProvider.API -> when {
                baseUrl.isBlank() || baseUrl.trim().toHttpUrlOrNull() == null ->
                    appContext.getString(R.string.call_audio_url_invalid, label)
                model.isBlank() ->
                    appContext.getString(R.string.call_audio_api_model_missing, label)
                else -> null
            }
            AudioProvider.ANDROID -> null
        }

    internal fun buildClient(): LLMClient? {
        val s = settingsRepository.load()
        if (!s.isConfigured) return null
        val fingerprint = "${s.provider}|${s.effectiveApiKey}|${s.effectiveBaseUrl}|${s.model}|${s.apiTimeoutSeconds}"
        return synchronized(clientCacheLock) {
            val cached = cachedClient
            if (cached != null && cachedClientFingerprint == fingerprint) {
                cached
            } else {
                LLMClient(
                    apiKey = s.effectiveApiKey,
                    baseUrl = s.effectiveBaseUrl,
                    model = s.model,
                    context = appContext,
                    apiTimeoutSeconds = s.apiTimeoutSeconds
                ).also {
                    cachedClient = it
                    cachedClientFingerprint = fingerprint
                }
            }
        }
    }

    private fun narrate(text: String, language: Language = currentLanguage()) {
        if (text.isBlank() || _state.value != CallState.THINKING || activeImportantSpeech) return
        val s = settingsRepository.load()
        if (s.ttsProvider == AudioProvider.NONE) {
            onNarrationTtsFailed(
                TtsFailures.of(TtsFailureType.DISABLED, appContext.stringLookup(), provider = AudioProvider.NONE)
            )
            return
        }
        val token = callToken
        val speechGen = speechGeneration
        ttsEngine.configureApi(s.effectiveTtsBaseUrl, s.effectiveTtsApiKey, s.ttsProvider)
        narrationJob?.cancel()
        narrationJob = scope.launch {
            val result = withTimeoutOrNull(shortSpeechTimeoutMs) {
                speakTextResult(text, language, token, speechGen)
            } ?: run {
                // Coroutine cancellation unwinds only this call request; do not
                // issue a global ttsEngine.stop() that could preempt panel speech.
                TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.TIMEOUT,
                        appContext.stringLookup(),
                        detail = "narration timeout",
                        messageOverride = appContext.getString(R.string.tts_error_callback_timeout)
                    )
                )
            }
            if (!isSpeechOwned(token, speechGen)) return@launch
            when (result) {
                is TtsResult.Success -> Unit
                is TtsResult.Cancelled -> Unit
                is TtsResult.Failure -> onNarrationTtsFailed(result.failure)
            }
        }
    }

    /**
     * Narration is auxiliary, so a broken TTS setup must not spam the user: the
     * first failure in a call is surfaced with its real reason and any repeats
     * are logged only.
     */
    internal fun onNarrationTtsFailed(failure: TtsFailure? = null) {
        val resolved = failure
            ?: ttsEngine.lastFailure
            ?: ttsEngine.lastLanguageUnavailable?.let { lang ->
                TtsFailures.of(
                    TtsFailureType.VOICE_MISSING,
                    appContext.stringLookup(),
                    missingLanguage = lang,
                    provider = AudioProvider.ANDROID
                )
            }
        when {
            resolved?.type == TtsFailureType.VOICE_MISSING -> {
                if (!voiceMissingReported) {
                    voiceMissingReported = true
                    reportError(resolved.message)
                }
            }
            !narrationErrorReported -> {
                narrationErrorReported = true
                reportError(resolved?.message ?: appContext.getString(R.string.call_error_tts_playback))
            }
            else -> {
                Log.w(TAG, "TTS narration failed during a call (already reported once)")
            }
        }
    }

    private fun canNarrate(category: Category): Boolean {
        val now = System.currentTimeMillis()
        return category != lastNarratedCategory || (now - lastNarrationTimeMs) > NARRATION_THROTTLE_MS
    }

    private fun pickTurnStartPhrase(lang: Language): String {
        val phrases = SpokenPhrases.turnStart(lang)
        val total = phrases.sumOf { it.second }
        var roll = kotlin.random.Random.nextFloat() * total
        for ((phrase, weight) in phrases) {
            roll -= weight
            if (roll <= 0f) return phrase
        }
        return phrases.last().first
    }

    /** Buzz/chime the turn's end, subject to the user's notification settings. */
    private fun triggerEndVibration() {
        val s = settingsRepository.load()
        CompletionFeedback.replyArrived(
            context = appContext,
            vibrate = s.notifyVibrationEnabled,
            chime = s.notifyChimeEnabled
        )
    }

    private fun triggerErrorVibration() = CompletionFeedback.error(appContext)

    companion object {
        private const val TAG = "CallSessionController"
        private const val NARRATION_THROTTLE_MS = 3_000L
        private const val CONFIRM_TIMEOUT_MS = 90_000L
        val CALLS_WORKING_ROOT: String get() = com.gotcha.data.GotchaStorage.callsRoot().absolutePath

        /**
         * Stable server-side prompt-cache key for every voice call. The static
         * system-prompt prefix is identical across calls, so sharing one key lets
         * the provider reuse the cached KV instead of re-warming it per call.
         * Distinct from the per-call random [AgentEngine.sessionId] (file identity).
         */
        /** Stored model label for Android-recognizer sessions (no model to choose). */
        private const val ANDROID_RECOGNIZER_MODEL = "android-speech-recognizer"

        private const val CALL_PROMPT_CACHE_KEY = "gotcha_voice_call"

        private const val CAPTURE_SETTLE_MS = 350L
        private const val QUESTION_TIMEOUT_MS = 30_000L
        private const val TOOL_TEXT_LIMIT = 300

        /** Trailing silence (API STT) before the hands-free mic auto-stops. */
        private const val HANDS_FREE_SILENCE_MS = 3_000L

        /** Trailing silence hint for the Android recognizer (best effort). */
        private const val ANDROID_SILENCE_MS = 2_000L

        /** Blank-listens before a hands-free call ends on its own. */
        private const val HANDS_FREE_SILENT_STRIKES = 2
    }
}
