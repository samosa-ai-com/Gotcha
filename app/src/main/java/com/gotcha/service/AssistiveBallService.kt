package com.gotcha.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.gotcha.MainActivity
import com.gotcha.R
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.SttEngine
import com.gotcha.audio.SttFailureType
import com.gotcha.audio.SttFailures
import com.gotcha.audio.TtsEngine
import com.gotcha.audio.TtsFailure
import com.gotcha.audio.TtsFailureType
import com.gotcha.audio.TtsFailures
import com.gotcha.audio.TtsResult
import com.gotcha.audio.VoiceCapture
import com.gotcha.audio.VoiceInputController
import com.gotcha.audio.VoiceInputPhase
import com.gotcha.audio.VoiceOrigin
import com.gotcha.audio.VoiceRecording
import com.gotcha.data.ChatHistoryRepository
import com.gotcha.data.SettingsRepository
import com.gotcha.data.WakeWordListeningMode
import com.gotcha.data.coalescedSettingsListener
import com.gotcha.data.settingsChangeNotifier
import com.gotcha.i18n.stringLookup
import com.gotcha.telemetry.FeatureEvents
import com.gotcha.telemetry.LensAction
import com.gotcha.telemetry.LensKind
import com.gotcha.telemetry.Telemetry
import com.gotcha.ui.AssistiveBallOverlay
import com.gotcha.ui.CallChatWindow
import com.gotcha.util.GotchaLog
import com.gotcha.util.HumanReadableError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Foreground service that hosts the floating assistive ball over other apps.
 *
 * When idle, the ball is shown. Long-press the ball (1s) to start a voice call.
 * During a call, the ball is hidden and replaced by three floating draggable
 * glass buttons (Mic, Stop, End). The buttons let the user push-to-talk,
 * interrupt the agent, or end the call. It owns its own STT/TTS engines
 * because the chat UI's ViewModel dies when another app is foregrounded.
 *
 * Started/stopped from the in-app toggle via [ACTION_START] / [ACTION_STOP].
 */
@Suppress("TooManyFunctions", "LargeClass")
class AssistiveBallService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var settingsRepository: SettingsRepository
    private lateinit var ttsEngine: TtsEngine
    private lateinit var sttEngine: SttEngine
    private var activeCompanionHistory = mutableListOf<com.gotcha.llm.ChatMessage>()

    /**
     * A Lens crop (base64 JPEG) waiting to be attached to the user's next panel
     * message. Set when the user picks "Ask about this"; cleared once consumed.
     */
    private var pendingCropImage: String? = null

    /** True while the panel mic is actively recording, so dismiss won't try to transcribe silence. */
    private var panelVoiceActive = false

    /** Service-owned read-aloud job and generation guard for the companion panel. */
    private var panelReadJob: Job? = null
    private var panelReadGeneration = 0L

    /** App-scoped voice recordings: the panel's mic session outlives the window. */
    private val voice: VoiceInputController by lazy { VoiceInputController.of(this) }

    /** The panel's API recording being captured, if any (durable store file). */
    private var panelCapture: VoiceCapture? = null

    /**
     * Partial text to carry into the next panel recognizer session. Try again
     * re-records (no raw audio from the recognizer) but must keep what it heard.
     */
    private var panelCarryPartial: String = ""

    /** The panel's Android-recognizer session, if any (no audio to keep). */
    private var panelRecognizerRecording: VoiceRecording? = null
    private lateinit var overlay: com.gotcha.ui.AssistiveBallOverlay
    private lateinit var chatWindow: CallChatWindow
    private lateinit var callController: CallSessionController
    private lateinit var wakeWordDetector: WakeWordDetector

    /**
     * Raw SharedPreferences used to observe wake-word setting changes while the
     * ball is running. Cached once so register/unregister hit the same instance
     * — `SharedPreferences` matches listeners by identity for unregister.
     */
    private lateinit var settingsPrefs: SharedPreferences

    /** Reacts to wake-word settings edits while the ball is running. */
    // Coalesced: every save notifies once per setting, and this reads them all.
    private val wakeWordSettingsWatcher = coalescedSettingsListener {
        val s = settingsRepository.load()
        if (!s.wakeWordEnabled || !s.assistiveBallEnabled) {
            wakeWordDetector.release()
            return@coalescedSettingsListener
        }
        // The key arrives encrypted; compare the value read back instead (see
        // settingsChangeNotifier's note). Restarting with a new threshold or a
        // new listening mode only makes sense while idle — the state collector
        // stops the detector whenever a call becomes active anyway.
        val settingsChanged = s.wakeWordSensitivity != appliedWakeWordSensitivity ||
            s.wakeWordListeningMode != appliedWakeWordMode
        if (settingsChanged && callController.state.value == CallState.IDLE) {
            maybeStartWakeWord()
        }
    }
    private var appliedWakeWordSensitivity: Float? = null
    private var appliedWakeWordMode: WakeWordListeningMode? = null

    /**
     * Re-evaluates the listener when the screen toggles, so the SCREEN_ON /
     * SCREEN_OFF listening modes track the display instead of waiting for a
     * settings edit or a call transition to re-arm.
     *
     * Guarded like the call-state and TTS collectors: a screen toggle must
     * never re-arm the listener while a call is active or the app is speaking
     * — those pauses are deliberate, and an unconditional re-arm here would
     * grab the microphone out from under the call's STT or from the app's own
     * voice.
     */
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF ->
                    if (callController.state.value == CallState.IDLE && !ttsEngine.isSpeaking.value) {
                        maybeStartWakeWord()
                    }
            }
        }
    }
    private lateinit var screenCompanionController: ScreenCompanionController
    private lateinit var screenCompanionPanel: com.gotcha.ui.ScreenCompanionPanelOverlay
    private lateinit var screenLensController: ScreenLensController
    private val webFetchTool by lazy { com.gotcha.tools.WebFetchTool() }
    private var cachedLlmClient: com.gotcha.llm.LLMClient? = null
    private var cachedLlmKey: String? = null

    /**
     * The companion panel's LLM client. Rebuilt whenever the settings it depends
     * on change, so edits in Settings take effect without restarting the service
     * (a plain `by lazy` pinned the very first values for the service's lifetime).
     *
     * [Settings.apiTimeoutSeconds] must be passed through: omitting it left the
     * client on LLMClient's `0L` default, which OkHttp reads as *no timeout*, so
     * a stalled request hung the panel on "Thinking..." forever — it has no stop
     * button, and the `catch` that would show an error never runs.
     */
    private val llmClient: com.gotcha.llm.LLMClient
        get() {
            val s = settingsRepository.load()
            val key = listOf(
                s.effectiveApiKey.hashCode(),
                s.effectiveBaseUrl,
                s.model,
                s.apiTimeoutSeconds
            ).joinToString("|")
            cachedLlmClient?.let { if (cachedLlmKey == key) return it }
            return com.gotcha.llm.LLMClient(
                apiKey = s.effectiveApiKey,
                baseUrl = s.effectiveBaseUrl,
                model = s.model,
                context = this,
                apiTimeoutSeconds = s.apiTimeoutSeconds
            ).also {
                cachedLlmClient = it
                cachedLlmKey = key
            }
        }

    val proactiveSessionManager = ProactiveSessionManager()

    override fun onCreate() {
        super.onCreate()
        instance = this
        settingsRepository = SettingsRepository(this)
        val s = settingsRepository.load()
        ttsEngine = TtsEngine(this, s.effectiveTtsBaseUrl, s.effectiveTtsApiKey)
        ttsEngine.configureApi(s.effectiveTtsBaseUrl, s.effectiveTtsApiKey, s.ttsProvider)
        sttEngine = SttEngine(this, s.effectiveSttBaseUrl, s.effectiveSttApiKey)
        callController = CallSessionController(
            appContext = applicationContext,
            scope = scope,
            settingsRepository = settingsRepository,
            sttEngine = sttEngine,
            ttsEngine = ttsEngine
        )
        wakeWordDetector = WakeWordDetector(
            context = applicationContext,
            scope = scope,
            sensitivityProvider = { settingsRepository.load().wakeWordSensitivity },
            onStarted = { },
            onDetected = ::onWakeWordDetected,
            onError = { message -> overlay.showError(message) }
        )

        settingsPrefs = settingsChangeNotifier(applicationContext)
        settingsPrefs.registerOnSharedPreferenceChangeListener(wakeWordSettingsWatcher)
        registerScreenStateReceiver()

        // Floating call buttons (shown during a call, hidden otherwise)
        chatWindow = CallChatWindow(this).apply {
            onStartMic = { callController.startMic() }
            onStopMic = { callController.stopMic() }
            onInterrupt = { callController.stopAgent() }
            onEndCall = { callController.endCall() }
        }

        setupScreenCompanionPanel()

        // Lens mode: interactive crop selection + capture.
        setupScreenLensController()

        // Screen Companion Controller
        setupScreenCompanionController()
        screenCompanionController.start()

        // Assistive ball (shown when idle, hidden during a call)
        overlay = AssistiveBallOverlay(this).apply {
            onDismiss = {
                callController.endCall()
                stopBall()
            }
            onOpenApp = {
                val intent = Intent(this@AssistiveBallService, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(MainActivity.EXTRA_FROM_ASSISTIVE_BALL, true)
                startActivity(intent)
            }
            onTakeScreenshot = { takeScreenshot() }
            onStartLens = { screenLensController.start() }
            onStartCall = { startCallFromBall() }
            onEndCall = { callController.endCall() }
            onToggleChatWindow = { } // no-op during calls (ball is hidden)
            onSmartActionSelected = { prompt ->
                Telemetry.track(FeatureEvents.lens(LensKind.COMPANION, LensAction.ofSuggestion(prompt)))
                handleSmartActionSelected(prompt, activeCompanionHistory)
            }
            onRequestClipboardCheck = {
                handleClipboardRead()
                screenCompanionController.triggerScan(force = true)
            }
            isCallActive = { callController.isActive() }
        }

        callController.onError = { message ->
            // The overlay card is the persistent mid-call surface; the call
            // window also shows a transient line so the error is visible right
            // where the user's eyes are, even if the card is off-screen.
            overlay.showError(message)
            chatWindow.showError(message)
        }
        callController.onActionRingColor = { color -> chatWindow.setActionRingColor(color) }
        callController.onCaptureChrome = { hide ->
            if (hide) {
                overlay.hideChromeForCapture()
                chatWindow.setVisibleForCapture(false)
            } else {
                overlay.showChromeAfterCapture()
                chatWindow.setVisibleForCapture(true)
            }
        }

        // Track call state → show/hide ball + buttons
        scope.launch {
            callController.state.collect { state ->
                val active = state != CallState.IDLE && state != CallState.ENDING
                if (active) {
                    // Pause, not release: a call ends and we re-arm within
                    // seconds, so keep the models loaded across it.
                    wakeWordDetector.pause()
                } else if (state == CallState.IDLE) {
                    maybeStartWakeWord()
                }
                if (active) {
                    chatWindow.show()
                } else if (state == CallState.IDLE) {
                    chatWindow.hide()
                }
                chatWindow.setState(state)
                chatWindow.setHandsFree(callController.isHandsFree)
                overlay.setCallActive(active)
            }
        }

        observeCallVoiceFailures()
        observeCallTtsFailures()

        // Proactively pause the wake-word listener while the app's own TTS is
        // playing (e.g. a companion-panel read-aloud that says "gotcha"). The
        // post-detection isSpeaking guard in onWakeWordDetected is a second
        // line of defence against self-triggering, but stopping the listener
        // here closes the race at the source — see privacy-data-retention.md §10.3.
        // pause() still hands the microphone back in full; it keeps only the
        // loaded ONNX models, which hold no audio. The privacy guarantee is
        // unchanged — what goes away is reloading 2.6 MB of models every time
        // the app speaks a sentence.
        scope.launch {
            ttsEngine.isSpeaking.collect { speaking ->
                if (speaking) {
                    wakeWordDetector.pause()
                } else if (callController.state.value == CallState.IDLE) {
                    maybeStartWakeWord()
                }
            }
        }

        sweepOrphanedCalls()
    }

    private fun handleSmartActionSelected(prompt: String, history: MutableList<com.gotcha.llm.ChatMessage>) {
        // Native structured actions are handled without an LLM round-trip.
        if (SmartActionDetector.isNativeAction(prompt)) {
            val decoded = SmartActionDetector.decode(prompt)
            if (decoded?.first == SmartActionDetector.TYPE_FETCH) {
                // "Summarize link": fetch the page text, then summarize it.
                handleFetchAndSummarize(decoded.second, history)
            } else {
                // dial / navigate / schedule → fire an Android intent.
                handleNativeAction(prompt)
            }
            return
        }
        // Only an explicit screenshot action attaches an image. (A generic prompt
        // that merely mentions "screen" must NOT pull one in.)
        val attachScreenshot = prompt.contains("screenshot", ignoreCase = true)
        screenCompanionPanel.show(prompt)
        overlay.isPanelOpen = true
        scope.launch {
            try {
                // The ball has no activity to raise a consent dialog from, so this
                // relies on the accessibility capture path. Without accessibility the
                // capture returns null and the prompt is left to the chat flow.
                val compressed = if (attachScreenshot) {
                    showingActivity(com.gotcha.ui.BallActivity.ACTING) {
                        DisplayTintGuard.get(applicationContext).withTintSuspended {
                            com.gotcha.tools.ScreenPerception.compressScreenshot(
                                maxDimension = 1024,
                                quality = 85
                            )
                        }
                    }
                } else {
                    null
                }

                val userMsg = if (compressed != null) {
                    com.gotcha.llm.visionUserMessage(prompt, compressed.base64, compressed.format)
                } else {
                    com.gotcha.llm.ChatMessage("user", kotlinx.serialization.json.JsonPrimitive(prompt))
                }
                history.clear()
                history.add(
                    com.gotcha.llm.ChatMessage(
                        "system",
                        kotlinx.serialization.json.JsonPrimitive(
                            "You are Screen Companion. Provide a short, precise answer."
                        )
                    )
                )
                history.add(userMsg)

                val response = showingActivity(com.gotcha.ui.BallActivity.THINKING) {
                    llmClient.chat(history.toList(), feature = com.gotcha.telemetry.LlmFeature.BALL)
                }
                val replyText = response.choices.firstOrNull()?.message?.textContent ?: getString(R.string.companion_no_response)
                history.add(
                    com.gotcha.llm.ChatMessage(
                        "assistant",
                        kotlinx.serialization.json.JsonPrimitive(replyText)
                    )
                )
                screenCompanionPanel.updateResponse(replyText)
            } catch (e: Exception) {
                screenCompanionPanel.updateResponse(
                    getString(R.string.companion_error, HumanReadableError.format(e, stringLookup()))
                )
            }
        }
    }

    /**
     * Fetch [url]'s content with [webFetchTool] and ask the LLM to summarize the
     * page *text* (never a screenshot). This is the correct behaviour for the
     * "Summarize link?" action — the earlier version wrongly attached a screenshot.
     */
    private fun handleFetchAndSummarize(url: String, history: MutableList<com.gotcha.llm.ChatMessage>) {
        screenCompanionPanel.show(getString(R.string.companion_summarize_link, url))
        overlay.isPanelOpen = true
        screenCompanionPanel.updateResponse(getString(R.string.companion_fetching, url))
        scope.launch {
            val fetched = showingActivity(com.gotcha.ui.BallActivity.ACTING) {
                withContext(Dispatchers.IO) { webFetchTool.fetch(url, "text") }
            }
            if (!fetched.success) {
                screenCompanionPanel.updateResponse(getString(R.string.companion_fetch_failed, fetched.message))
                return@launch
            }
            screenCompanionPanel.updateResponse(getString(R.string.companion_summarizing))
            try {
                history.clear()
                history.add(
                    com.gotcha.llm.ChatMessage(
                        "system",
                        kotlinx.serialization.json.JsonPrimitive(
                            "You are Screen Companion. Summarize the provided web page content " +
                                "concisely: a one-line gist, then 3-5 key bullet points."
                        )
                    )
                )
                history.add(
                    com.gotcha.llm.ChatMessage(
                        "user",
                        kotlinx.serialization.json.JsonPrimitive(
                            "Summarize this page ($url):\n\n${fetched.message.take(MAX_FETCH_CHARS)}"
                        )
                    )
                )
                val response = showingActivity(com.gotcha.ui.BallActivity.THINKING) {
                    llmClient.chat(history.toList(), feature = com.gotcha.telemetry.LlmFeature.BALL)
                }
                val replyText = response.choices.firstOrNull()?.message?.textContent ?: getString(R.string.companion_no_response)
                history.add(
                    com.gotcha.llm.ChatMessage("assistant", kotlinx.serialization.json.JsonPrimitive(replyText))
                )
                screenCompanionPanel.updateResponse(replyText)
            } catch (e: Exception) {
                screenCompanionPanel.updateResponse(
                    getString(R.string.companion_error, HumanReadableError.format(e, stringLookup()))
                )
            }
        }
    }

    private fun setupScreenLensController() {
        screenLensController = ScreenLensController(
            context = this,
            scope = scope,
            onAskAboutCrop = { base64 ->
                openCompanionWithImage(base64)
            },
            onContextualAction = { prompt ->
                Telemetry.track(FeatureEvents.lens(LensKind.LENS, LensAction.ofSuggestion(prompt)))
                handleSmartActionSelected(prompt, activeCompanionHistory)
            },
            onImagePrompt = { base64, prompt ->
                openCompanionWithImageAndQuery(base64, prompt)
            },
            onOcrToClipboard = { bitmap ->
                ocrCropToClipboard(bitmap)
            },
            onError = { overlay.showError(it) },
            onCaptureChrome = { hide ->
                if (hide) {
                    overlay.hideChromeForCapture()
                    chatWindow.setVisibleForCapture(false)
                    screenCompanionPanel.setVisibleForCapture(false)
                } else {
                    overlay.showChromeAfterCapture()
                    chatWindow.setVisibleForCapture(true)
                    screenCompanionPanel.setVisibleForCapture(true)
                }
            }
        )
    }

    private fun setupScreenCompanionController() {
        screenCompanionController = ScreenCompanionController(
            context = this,
            scope = scope,
            onSmartActionReady = { label, prompt ->
                overlay.setSmartActionAvailable(label, prompt)
            },
            onSmartActionPairReady = { label, prompt, altLabel, altPrompt ->
                overlay.setSmartActionAvailable(label, prompt, altLabel, altPrompt)
            },
            onReadClipboardRequest = { handleClipboardRead() }
        )
    }

    /** Read the clipboard (via a focus-stealing activity) and offer a smart action. */
    private fun handleClipboardRead() {
        GotchaLog.d("AssistiveBallService") { "onReadClipboardRequest called" }
        overlay.readClipboardWithFocus { clip ->
            GotchaLog.d("AssistiveBallService") {
                "readClipboardWithFocus: null=${clip == null}, count=${clip?.itemCount ?: 0}"
            }
            com.gotcha.service.GotchaAccessibilityService.lastClipboardData = clip
            val clipText = clip?.getItemAt(0)?.text?.toString()
            GotchaLog.d("AssistiveBallService") { "clip length=${clipText?.length ?: 0}" }
            if (clipText.isNullOrBlank()) {
                GotchaLog.d("AssistiveBallService") { "clipText is null or blank, not setting smart action" }
                return@readClipboardWithFocus
            }
            val url = SmartActionDetector.extractUrl(clipText)
            if (url != null) {
                GotchaLog.d("AssistiveBallService") { "Setting smart action: Summarize link ($url)" }
                val fetch = SmartActionDetector.fetchAction(url, stringLookup())
                overlay.setSmartActionAvailable(fetch.label, fetch.prompt)
                return@readClipboardWithFocus
            }
            val settings = runCatching { com.gotcha.data.SettingsRepository(applicationContext).load() }.getOrNull()
            val preferredLang = settings?.preferredLanguage ?: "English"
            val preferredCurr = settings?.preferredCurrency ?: "USD"
            val isAlreadyTargetLang = SmartActionDetector.isTextInLanguage(clipText, preferredLang)

            val smart = SmartActionDetector.detect(
                clipText,
                allowChat = true,
                targetCurrency = preferredCurr,
                targetLanguage = preferredLang,
                strings = stringLookup()
            )

            if (!isAlreadyTargetLang) {
                val translateLabel = getString(R.string.ball_translate_clip, SmartActionDetector.snippet(clipText, 20))
                val translatePrompt = "Translate the copied text to $preferredLang:\n\n$clipText"

                if (smart != null && smart.actionType != ActionType.LLM_TRANSLATE) {
                    overlay.setSmartActionPairAvailable(
                        translateLabel,
                        translatePrompt,
                        smart.label,
                        smart.prompt
                    )
                } else {
                    overlay.setSmartActionAvailable(translateLabel, translatePrompt)
                }
            } else if (smart != null) {
                overlay.setSmartActionAvailable(smart.label, smart.prompt)
            } else {
                overlay.setSmartActionAvailable(
                    getString(R.string.ball_summarize_clip, SmartActionDetector.snippet(clipText, 24)),
                    "Summarize the copied text:\n\n$clipText"
                )
            }
        }
    }

    /**
     * Resolve a native structured action (encoded by [SmartActionDetector]) into
     * an Android system intent — navigate on a map, open the dialer, or create a
     * calendar event. Failures are surfaced on the ball's error card.
     */
    /**
     * Build the "new event" intent from a `yyyy-MM-dd|HH:mm|title` payload.
     *
     * The date has to be resolved before it gets here: handed the words "Monday"
     * or "Jul 26", a calendar app has nothing to resolve them against and drops
     * the event on today. A payload with no parseable date — anything encoded
     * before this format existed — still opens the composer with a title, which
     * is what the old behaviour was.
     */
    private fun calendarInsertIntent(payload: String): Intent {
        val parts = payload.split(SmartActionDetector.PAYLOAD_SEP, limit = CALENDAR_PAYLOAD_FIELDS)
        val title = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: payload
        return Intent(Intent.ACTION_INSERT).apply {
            data = android.provider.CalendarContract.Events.CONTENT_URI
            putExtra(android.provider.CalendarContract.Events.TITLE, title)

            val date = parts.getOrNull(0)
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { java.time.LocalDate.parse(it) }.getOrNull() }
                ?: return@apply
            val time = parts.getOrNull(1)
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { java.time.LocalTime.parse(it) }.getOrNull() }

            val start = if (time != null) date.atTime(time) else date.atStartOfDay()
            val beginMs = start.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val durationMs = if (time != null) DEFAULT_EVENT_DURATION_MS else DAY_MS
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_BEGIN_TIME, beginMs)
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_END_TIME, beginMs + durationMs)
            // A day with no clock time is an all-day event, not one starting at midnight.
            putExtra(android.provider.CalendarContract.EXTRA_EVENT_ALL_DAY, time == null)
        }
    }

    private fun handleNativeAction(prompt: String) {
        val decoded = SmartActionDetector.decode(prompt) ?: return
        val (type, payload) = decoded
        try {
            val intent = when (type) {
                SmartActionDetector.TYPE_NAVIGATE ->
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=" + android.net.Uri.encode(payload)))
                SmartActionDetector.TYPE_DIAL ->
                    Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:" + android.net.Uri.encode(payload)))
                SmartActionDetector.TYPE_CALENDAR -> calendarInsertIntent(payload)
                SmartActionDetector.TYPE_SMS ->
                    Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:" + android.net.Uri.encode(payload)))
                SmartActionDetector.TYPE_VIEW ->
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse(payload))
                SmartActionDetector.TYPE_MAILTO ->
                    Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("mailto:" + android.net.Uri.encode(payload)))
                SmartActionDetector.TYPE_SHARE ->
                    Intent.createChooser(
                        Intent(Intent.ACTION_SEND).apply {
                            this.type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, payload)
                        },
                        getString(R.string.action_share)
                    )
                SmartActionDetector.TYPE_CONTACT ->
                    Intent(Intent.ACTION_INSERT).apply {
                        data = android.provider.ContactsContract.Contacts.CONTENT_URI
                        putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, payload)
                    }
                SmartActionDetector.TYPE_WHATSAPP -> {
                    val cleanPhone = payload.replace(Regex("[^0-9+]"), "")
                    val uri = android.net.Uri.parse("https://api.whatsapp.com/send?phone=" + android.net.Uri.encode(cleanPhone))
                    Intent(Intent.ACTION_VIEW, uri)
                }
                SmartActionDetector.TYPE_COPY -> {
                    val clipManager = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    clipManager?.setPrimaryClip(android.content.ClipData.newPlainText("Gotcha", payload))
                    android.widget.Toast.makeText(
                        this,
                        getString(R.string.ball_copied_to_clipboard),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                    null
                }
                SmartActionDetector.TYPE_CONVERT -> {
                    val parts = payload.split("|")
                    val price = parts.getOrNull(0) ?: payload
                    val targetCurr = parts.getOrNull(1) ?: "USD"
                    scope.launch(Dispatchers.IO) {
                        val result = CurrencyExchangeService.convert(price, targetCurr)
                        withContext(Dispatchers.Main) {
                            if (result != null) {
                                overlay.showCard(result, showClose = true)
                            } else {
                                overlay.showError(getString(R.string.ball_could_not_fetch_exchange_rate, price))
                            }
                        }
                    }
                    null
                }
                else -> null
            } ?: return
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } catch (e: Exception) {
            overlay.showError(
                getString(R.string.ball_couldn_t_open_action, HumanReadableError.format(e, stringLookup()))
            )
        }
    }

    /**
     * Open the Screen Companion panel with a Lens crop attached, but do NOT query
     * the LLM yet — the user types their own question, and the image rides along
     * with that first message (see [pendingCropImage] handling in [setupScreenCompanionPanel]).
     */
    private fun openCompanionWithImage(base64Jpeg: String) {
        activeCompanionHistory.clear()
        activeCompanionHistory.add(
            com.gotcha.llm.ChatMessage(
                "system",
                kotlinx.serialization.json.JsonPrimitive(
                    "You are Screen Companion. The user has attached a captured screen region. " +
                        "Answer their question about it precisely."
                )
            )
        )
        pendingCropImage = base64Jpeg
        overlay.isPanelOpen = true
        screenCompanionPanel.show(getString(R.string.ball_region_attached_ask_a_question))
        screenCompanionPanel.updateResponse(getString(R.string.ball_ask_me_anything_about_the))
    }

    /**
     * Open the panel with a Lens crop attached AND immediately query the LLM with
     * [prompt] (used by the inline "Translate" chip on image regions).
     */
    private fun openCompanionWithImageAndQuery(base64Jpeg: String, prompt: String) {
        activeCompanionHistory.clear()
        activeCompanionHistory.add(
            com.gotcha.llm.ChatMessage(
                "system",
                kotlinx.serialization.json.JsonPrimitive(
                    "You are Screen Companion. The user has attached a captured screen region."
                )
            )
        )
        activeCompanionHistory.add(com.gotcha.llm.visionUserMessage(prompt, base64Jpeg, "jpeg"))
        overlay.isPanelOpen = true
        screenCompanionPanel.show(getString(R.string.ball_region_attached))
        screenCompanionPanel.updateResponse(getString(R.string.ball_thinking))
        val currentHistory = activeCompanionHistory.toList()
        scope.launch {
            try {
                val response = showingActivity(com.gotcha.ui.BallActivity.THINKING) {
                    llmClient.chat(currentHistory, feature = com.gotcha.telemetry.LlmFeature.BALL)
                }
                val replyText = response.choices.firstOrNull()?.message?.textContent ?: getString(R.string.companion_no_response)
                activeCompanionHistory.add(
                    com.gotcha.llm.ChatMessage("assistant", kotlinx.serialization.json.JsonPrimitive(replyText))
                )
                screenCompanionPanel.updateResponse(replyText)
            } catch (e: Exception) {
                screenCompanionPanel.updateResponse(
                    getString(R.string.companion_error, HumanReadableError.format(e, stringLookup()))
                )
            }
        }
    }

    /** OCR a Lens crop via the build's on-device text recognition and copy to clipboard. */
    private fun ocrCropToClipboard(bitmap: android.graphics.Bitmap) {
        scope.launch {
            try {
                val text = showingActivity(com.gotcha.ui.BallActivity.ACTING) {
                    ScreenTextRecognizer.recognize(bitmap)
                }.trim()
                if (text.isBlank()) {
                    showToast(getString(R.string.ball_no_text_found_in_selection))
                } else {
                    val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Lens text", text))
                    showToast(getString(R.string.ball_copied_to_clipboard))
                }
            } catch (e: Exception) {
                showToast(getString(R.string.ball_couldn_t_read_text, HumanReadableError.format(e, stringLookup())))
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
    }

    /**
     * Run [block] with the ball showing [state].
     *
     * The ball is the only piece of Gotcha on screen while the companion panel
     * is working, and until now it sat perfectly still through every model call
     * — the in-app indicator breathed and its counterpart over other apps did
     * not. This is what tells it when to.
     *
     * Ref-counted because these overlap: a Lens crop can be summarising while a
     * clipboard action fetches. The last one out turns the ring off, so a
     * finishing call cannot clear a ring that another is still using.
     */
    private suspend fun <T> showingActivity(
        state: com.gotcha.ui.BallActivity,
        block: suspend () -> T
    ): T {
        activityDepth.incrementAndGet()
        overlay.setActivity(state)
        try {
            return block()
        } finally {
            if (activityDepth.decrementAndGet() <= 0) {
                overlay.setActivity(com.gotcha.ui.BallActivity.IDLE)
            }
        }
    }

    private val activityDepth = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * The panel and the call share one microphone. Refuse honestly (after
     * telling the user) instead of cutting off a panel recording.
     */
    private fun panelOwnsMicForCall(): Boolean {
        if (!panelVoiceActive) return false
        overlay.showError(getString(R.string.voice_mic_in_use_panel))
        return true
    }

    private fun startCallFromBall() {
        if (panelOwnsMicForCall()) return
        callController.startCall()
    }

    private fun showToast(msg: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /** Sticky transcription failure and busy state on the call window: no timer, Retry/Cancel only. */
    private fun observeCallVoiceFailures() {
        scope.launch {
            callController.voiceFailure.collect { failure ->
                if (failure == null) {
                    chatWindow.hideVoiceFailure()
                    return@collect
                }
                chatWindow.showVoiceFailure(
                    message = failure.message,
                    canRetry = failure.canRetry,
                    onRetry = { callController.retryVoiceTranscription() },
                    onCancel = { callController.cancelVoiceFailure() },
                    onUsePartial = if (failure.partialTranscript.isBlank()) {
                        null
                    } else {
                        { callController.usePartialVoiceTranscript() }
                    }
                )
            }
        }
        scope.launch {
            callController.isVoiceTranscribing.collect { transcribing ->
                chatWindow.setTranscribing(transcribing)
            }
        }
    }

    /** Sticky TTS failure card on the call window, kept independent of voice recording failures. */
    private fun observeCallTtsFailures() {
        scope.launch {
            callController.ttsFailure.collect { failure ->
                if (failure == null) {
                    chatWindow.hideTtsFailure()
                    return@collect
                }
                chatWindow.showTtsFailure(
                    message = failure.message,
                    canRetry = failure.canRetry,
                    onRetry = { callController.retryTts() },
                    onDismiss = { callController.dismissTtsFailure() }
                )
            }
        }
    }

    private fun setupScreenCompanionPanel() {
        observePanelVoiceFailures()
        screenCompanionPanel = com.gotcha.ui.ScreenCompanionPanelOverlay(this).apply {
            onDismiss = {
                overlay.isPanelOpen = false
                activeCompanionHistory.clear()
                pendingCropImage = null
                // Only stop/transcribe if the mic was actually recording; otherwise
                // a no-op stop would surface a spurious "Transcription failed" toast.
                if (panelVoiceActive) {
                    stopPanelVoiceInput()
                } else {
                    // Closing the panel is not Cancel. Leave any in-flight
                    // capture on disk and settle it into the sticky card so it
                    // can still be retried or explicitly discarded.
                    sttEngine.cancelListening(
                        settingsRepository.load().sttProvider,
                        discardRecording = false
                    )
                    settleOrphanPanelCaptures()
                }
                stopPanelReadAloud(clearFailure = true)
            }
            onStartVoiceInput = { startPanelVoiceInput() }
            onStopVoiceInput = { stopPanelVoiceInput() }
            onReadAloud = { text -> readPanelResponseAloud(text) }
            onStopReadAloud = { stopPanelReadAloud(clearFailure = false) }
            onSendInput = { input ->
                // If a Lens crop is pending, attach it to this first message.
                val pending = pendingCropImage
                val userMsg = if (pending != null) {
                    pendingCropImage = null
                    com.gotcha.llm.visionUserMessage(input, pending, "jpeg")
                } else {
                    com.gotcha.llm.ChatMessage("user", kotlinx.serialization.json.JsonPrimitive(input))
                }
                activeCompanionHistory.add(userMsg)
                val currentHistory = activeCompanionHistory.toList()
                updateResponse(getString(R.string.ball_thinking))
                scope.launch {
                    try {
                        val response = showingActivity(com.gotcha.ui.BallActivity.THINKING) {
                            llmClient.chat(currentHistory, feature = com.gotcha.telemetry.LlmFeature.BALL)
                        }
                        val replyText = response.choices.firstOrNull()?.message?.textContent ?: getString(R.string.companion_no_response)
                        activeCompanionHistory.add(
                            com.gotcha.llm.ChatMessage(
                                "assistant",
                                kotlinx.serialization.json.JsonPrimitive(replyText)
                            )
                        )
                        updateResponse(replyText)
                    } catch (e: Exception) {
                        updateResponse(getString(R.string.ball_error, HumanReadableError.format(e, stringLookup())))
                    }
                }
            }
        }
    }

    // ---- Screen Companion panel voice I/O (STT / TTS) ----

    /** Start voice typing in the panel using the configured STT provider. */
    private fun startPanelVoiceInput() {
        val panelState = voice.state(VoiceOrigin.BALL_PANEL)
        if (panelVoiceActive ||
            panelState.phase == VoiceInputPhase.TRANSCRIBING ||
            panelState.failure != null ||
            panelState.pendingTranscript != null
        ) {
            screenCompanionPanel.setListening(panelVoiceActive)
            return
        }
        // One mic owner at a time: the call controller shares the STT engine.
        if (callController.isActive()) {
            overlay.showError(getString(R.string.voice_mic_in_use_call))
            screenCompanionPanel.setListening(false)
            return
        }
        val s = settingsRepository.load()
        sttEngine.configureApi(s.effectiveSttBaseUrl, s.effectiveSttApiKey)
        when {
            s.sttProvider == AudioProvider.ANDROID -> {
                sttEngine.configureAndroid(s.androidSttService, s.androidSttOnDeviceOnly)
                if (!hasMicPermission()) {
                    overlay.showError(getString(R.string.ball_microphone_permission_not_granted))
                    screenCompanionPanel.setListening(false)
                    return
                }
                val carriedPartial = panelCarryPartial
                panelCarryPartial = ""
                val recording = voice.beginRecognizer(
                    VoiceOrigin.BALL_PANEL,
                    AudioProvider.ANDROID,
                    ANDROID_RECOGNIZER_MODEL,
                    s.effectiveVoiceLanguage.bcp47,
                    partialTranscript = carriedPartial
                )
                panelRecognizerRecording = recording
                val started = sttEngine.startAndroidListening(s.effectiveVoiceLanguage) { failure ->
                    panelVoiceActive = false
                    if (panelRecognizerRecording?.id == recording?.id) panelRecognizerRecording = null
                    screenCompanionPanel.setListening(false)
                    if (recording != null) {
                        voice.fail(recording, failure, sttEngine.lastPartialTranscript)
                    } else {
                        voice.failWithoutRecording(VoiceOrigin.BALL_PANEL, failure)
                    }
                }
                if (started) {
                    panelVoiceActive = true
                } else {
                    screenCompanionPanel.setListening(false)
                    val failure = sttEngine.androidFailure
                        ?: SttFailures.of(SttFailureType.CONFIG, stringLookup())
                    if (recording != null) {
                        voice.fail(recording, failure)
                    } else {
                        voice.failWithoutRecording(VoiceOrigin.BALL_PANEL, failure)
                    }
                }
            }
            s.sttProvider.isApiBased() -> {
                if (s.effectiveSttBaseUrl.isBlank() || s.sttApiModel.isBlank()) {
                    overlay.showError(
                        if (s.sttProvider == AudioProvider.SAMOSA_AI) {
                            "Configure Samosa AI for STT in settings (sign in + select a model)."
                        } else {
                            "Configure an STT API URL and model in settings."
                        }
                    )
                    screenCompanionPanel.setListening(false)
                    return
                }
                if (!hasMicPermission()) {
                    overlay.showError(getString(R.string.ball_microphone_permission_not_granted))
                    screenCompanionPanel.setListening(false)
                    return
                }
                val capture = voice.beginCapture(
                    origin = VoiceOrigin.BALL_PANEL,
                    provider = s.sttProvider,
                    model = s.sttApiModel,
                    language = s.sttLanguage.ifBlank { s.effectiveVoiceLanguage.iso639 },
                    contentType = "audio/m4a",
                    baseUrl = s.effectiveSttBaseUrl
                )
                if (capture == null) {
                    screenCompanionPanel.setListening(false)
                    return
                }
                if (sttEngine.startRecording(capture.file)) {
                    panelCapture = capture
                    panelVoiceActive = true
                } else {
                    voice.fail(
                        capture.recording,
                        SttFailures.of(SttFailureType.AUDIO, stringLookup(), "recorder did not start")
                    )
                    screenCompanionPanel.setListening(false)
                }
            }
            else -> {
                overlay.showError(getString(R.string.ball_no_stt_provider_configured_enable))
                screenCompanionPanel.setListening(false)
            }
        }
    }

    /**
     * Stop voice typing, transcribe, and append the result to the panel input.
     * A failure keeps the audio and shows the panel's sticky Retry/Cancel card.
     */
    private fun stopPanelVoiceInput() {
        // Nothing was recording — don't run a transcribe that would fail on silence.
        if (!panelVoiceActive) {
            screenCompanionPanel.setListening(false)
            return
        }
        panelVoiceActive = false
        screenCompanionPanel.setListening(false)
        val s = settingsRepository.load()
        val provider = s.sttProvider
        if (provider == AudioProvider.NONE) {
            return
        }
        sttEngine.configureApi(s.effectiveSttBaseUrl, s.effectiveSttApiKey)
        val targetSession = screenCompanionPanel.currentSessionId
        if (provider == AudioProvider.ANDROID) {
            val recording = panelRecognizerRecording
            panelRecognizerRecording = null
            if (recording != null) {
                voice.markTranscribing(recording)
            } else {
                screenCompanionPanel.setTranscribing(true)
            }
            scope.launch {
                try {
                    val result = sttEngine.stopAndroidListeningResult()
                    if (result.text.isBlank()) {
                        val failure = result.failure ?: SttFailures.of(SttFailureType.NO_SPEECH, stringLookup())
                        if (recording != null) {
                            voice.fail(recording, failure, sttEngine.lastPartialTranscript)
                        } else {
                            screenCompanionPanel.setTranscribing(false)
                            voice.failWithoutRecording(VoiceOrigin.BALL_PANEL, failure)
                        }
                        return@launch
                    }
                    if (recording != null) {
                        voice.deliverTranscript(recording, result.text) { text, ack ->
                            screenCompanionPanel.appendVoiceInputForSession(targetSession, text, ack)
                        }
                    } else {
                        screenCompanionPanel.appendVoiceInputForSession(targetSession, result.text) {
                            screenCompanionPanel.setTranscribing(false)
                        }
                    }
                } catch (e: CancellationException) {
                    if (recording == null) {
                        screenCompanionPanel.setTranscribing(false)
                    } else if (voice.state(recording.origin).let {
                            it.recordingId == recording.id && it.phase == VoiceInputPhase.TRANSCRIBING
                        }
                    ) {
                        val partial = sttEngine.lastPartialTranscript
                        if (partial.isNotBlank()) {
                            voice.fail(recording, SttFailures.of(SttFailureType.INTERRUPTED, stringLookup()), partial)
                        } else {
                            voice.cancel(recording.id)
                        }
                    }
                    throw e
                }
            }
            return
        }
        val capture = panelCapture
        panelCapture = null
        capture?.let { voice.markTranscribing(it.recording) }
        scope.launch {
            val stop = sttEngine.stopRecording()
            if (capture == null) {
                screenCompanionPanel.setTranscribing(false)
                return@launch
            }
            if (!stop.hasAudio) {
                voice.fail(
                    capture.recording,
                    SttFailures.fromEmptyStop(stop, stringLookup())
                )
                return@launch
            }
            val recording = voice.markCaptured(capture, stop.durationMs, nextPhase = VoiceInputPhase.TRANSCRIBING)
            voice.transcribe(
                recording = recording,
                transcriber = { file ->
                    sttEngine.transcribeApi(
                        audioFile = file,
                        model = recording.model.ifBlank { s.sttApiModel },
                        language = recording.language,
                        contentType = recording.contentType
                    )
                },
                onDeliver = { text, ack ->
                    screenCompanionPanel.appendVoiceInputForSession(targetSession, text, ack)
                }
            )
        }
    }

    /** Retry the panel's failed recording from its saved file, or re-listen for a recognizer session. */
    private fun retryPanelVoiceInput() {
        val failure = voice.state(VoiceOrigin.BALL_PANEL).failure ?: return
        if (!failure.canRetry || failure.requiresReRecord) {
            // Re-recording (the recognizer keeps no audio) must not throw away
            // what it already heard: the new session inherits the partial.
            panelCarryPartial = failure.partialTranscript
            if (failure.recordingId.isNotBlank()) voice.cancel(failure.recordingId)
            startPanelVoiceInput()
            return
        }
        val targetSession = screenCompanionPanel.currentSessionId
        voice.retry(
            failure.recordingId,
            onDeliver = { text, ack ->
                screenCompanionPanel.appendVoiceInputForSession(targetSession, text, ack)
            }
        )
    }

    /**
     * The panel closed while a capture was still marked in flight (nothing was
     * transcribing it). Keep the file and show the honest interrupted state
     * instead of deleting or orphaning it.
     */
    private fun settleOrphanPanelCaptures() {
        // A failure that already explains itself wins over "interrupted".
        val alreadyExplained = voice.state(VoiceOrigin.BALL_PANEL).failure != null
        panelCapture?.let { capture ->
            panelCapture = null
            if (alreadyExplained) return@let
            val stop = sttEngine.stopRecording()
            val recording = if (stop.hasAudio) {
                voice.markCaptured(capture, stop.durationMs)
            } else {
                capture.recording
            }
            voice.fail(recording, SttFailures.of(SttFailureType.INTERRUPTED, stringLookup()))
        }
        panelRecognizerRecording?.let { recording ->
            panelRecognizerRecording = null
            if (alreadyExplained) return@let
            val partial = sttEngine.lastPartialTranscript
            if (partial.isNotBlank()) {
                voice.fail(
                    recording,
                    SttFailures.of(SttFailureType.INTERRUPTED, stringLookup()),
                    partial
                )
            } else {
                voice.cancel(recording.id)
            }
        }
    }

    /**
     * Append the text the recognizer did hear. Using it is the explicit
     * hand-off that makes the failed recording no longer needed.
     */
    private fun usePartialPanelVoiceInput() {
        val failure = voice.state(VoiceOrigin.BALL_PANEL).failure ?: return
        val partial = failure.partialTranscript
        if (partial.isBlank()) return
        val targetSession = screenCompanionPanel.currentSessionId
        screenCompanionPanel.appendVoiceInputForSession(targetSession, partial) { delivered ->
            if (!delivered) return@appendVoiceInputForSession
            if (failure.recordingId.isNotBlank()) {
                voice.cancel(failure.recordingId)
            } else {
                voice.cancel(null, VoiceOrigin.BALL_PANEL)
            }
        }
    }

    private fun insertPendingPanelTranscript(recordingId: String, text: String) {
        val targetSession = screenCompanionPanel.currentSessionId
        screenCompanionPanel.appendVoiceInputForSession(targetSession, text) { delivered ->
            if (delivered) voice.acknowledgeTranscript(recordingId)
        }
    }

    private fun dismissPendingPanelTranscript(recordingId: String) {
        voice.cancel(recordingId)
    }

    private fun cancelPanelVoiceInput() {
        val failure = voice.state(VoiceOrigin.BALL_PANEL).failure
        if (failure == null) {
            screenCompanionPanel.hideVoiceFailure()
        } else if (failure.recordingId.isNotBlank()) {
            voice.cancel(failure.recordingId)
        } else {
            voice.cancel(null, VoiceOrigin.BALL_PANEL)
        }
    }

    /** Keeps the panel's sticky voice cards in step with the recording's state. */
    private fun observePanelVoiceFailures() {
        scope.launch {
            voice.states.collect { states ->
                val panelState = states[VoiceOrigin.BALL_PANEL]
                screenCompanionPanel.setTranscribing(panelState?.phase == VoiceInputPhase.TRANSCRIBING)
                val failure = panelState?.failure
                if (failure == null) {
                    screenCompanionPanel.hideVoiceFailure()
                } else {
                    screenCompanionPanel.showVoiceFailure(
                        message = failure.message,
                        canRetry = failure.canRetry,
                        onRetry = ::retryPanelVoiceInput,
                        onCancel = ::cancelPanelVoiceInput,
                        onUsePartial = if (failure.partialTranscript.isBlank()) {
                            null
                        } else {
                            ::usePartialPanelVoiceInput
                        }
                    )
                }
                val pending = panelState?.pendingTranscript
                if (pending == null) {
                    screenCompanionPanel.hidePendingTranscript()
                } else {
                    screenCompanionPanel.showPendingTranscript(
                        text = pending.text,
                        onInsert = { insertPendingPanelTranscript(pending.recordingId, pending.text) },
                        onDismiss = { dismissPendingPanelTranscript(pending.recordingId) }
                    )
                }
            }
        }
    }

    /** Read the panel's current response aloud using the configured TTS provider. */
    private fun readPanelResponseAloud(text: String) {
        val gen = ++panelReadGeneration
        panelReadJob?.cancel()
        panelReadJob = null
        ttsEngine.stop()
        screenCompanionPanel.hideTtsFailure()
        val s = settingsRepository.load()
        if (s.ttsProvider == AudioProvider.NONE) {
            screenCompanionPanel.setSpeaking(false)
            showPanelTtsFailure(
                TtsFailures.of(TtsFailureType.DISABLED, stringLookup(), provider = AudioProvider.NONE),
                text
            )
            return
        }
        ttsEngine.configureApi(s.effectiveTtsBaseUrl, s.effectiveTtsApiKey, s.ttsProvider)
        panelReadJob = scope.launch {
            screenCompanionPanel.setSpeaking(true)
            try {
                when (
                    val result = ttsEngine.speakResult(
                        text = text,
                        provider = s.ttsProvider,
                        apiModel = s.ttsApiModel,
                        voice = s.ttsVoice,
                        language = s.effectiveVoiceLanguage,
                        androidEngine = s.androidTtsEngine,
                        androidVoice = s.androidTtsVoice
                    )
                ) {
                    is TtsResult.Success -> if (gen == panelReadGeneration) {
                        screenCompanionPanel.hideTtsFailure()
                    }
                    is TtsResult.Cancelled -> Unit
                    is TtsResult.Failure -> if (gen == panelReadGeneration) {
                        showPanelTtsFailure(result.failure, text)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (gen == panelReadGeneration) {
                    screenCompanionPanel.setSpeaking(false)
                    panelReadJob = null
                }
            }
        }
    }

    private fun stopPanelReadAloud(clearFailure: Boolean) {
        panelReadGeneration++
        panelReadJob?.cancel()
        panelReadJob = null
        ttsEngine.stop()
        screenCompanionPanel.setSpeaking(false)
        if (clearFailure) screenCompanionPanel.hideTtsFailure()
    }

    private fun showPanelTtsFailure(failure: TtsFailure, text: String) {
        screenCompanionPanel.showTtsFailure(
            message = failure.message,
            canRetry = failure.type != TtsFailureType.EMPTY_TEXT && text.isNotBlank(),
            onRetry = { readPanelResponseAloud(text) },
            onDismiss = { screenCompanionPanel.hideTtsFailure() },
            onOpenSettings = if (failure.type.openSettingsSuggested) {
                { openSpeechSettings() }
            } else {
                null
            }
        )
    }

    private fun openSpeechSettings() {
        val intent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(MainActivity.EXTRA_OPEN_SPEECH_SETTINGS, true)
        startActivity(intent)
    }

    private fun hasMicPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.RECORD_AUDIO
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun onWakeWordDetected() {
        wakeWordDetector.pause()
        if (ttsEngine.isSpeaking.value) {
            // The app was reading something aloud (e.g. a screen read-aloud that
            // happened to contain "gotcha") — never start a call from our own
            // voice.
            //
            // Deliberately does not re-arm here. Doing so put the listener back
            // on the mic *while the app was still talking*, so the rest of the
            // utterance could trigger this path again and again. The isSpeaking
            // collector re-arms as soon as the app goes quiet, which is the
            // moment listening should resume.
            return
        }
        // The panel is dictating through the same STT engine. Do not start a
        // call on top of it: keep the panel recording and its state intact,
        // tell the user why, and re-arm the wake word for after they finish.
        if (panelOwnsMicForCall()) {
            com.gotcha.telemetry.Telemetry.track(com.gotcha.telemetry.TelemetryEvents.wakeWord(false))
            maybeStartWakeWord()
            return
        }
        val s = settingsRepository.load()
        com.gotcha.audio.CompletionFeedback.replyArrived(
            this,
            vibrate = s.notifyVibrationEnabled,
            chime = false
        )
        // The call hides the ball almost immediately, so the visual ack has to
        // be kicked off before it starts — see AssistiveBallOverlay.playWakeAnimation.
        overlay.playWakeAnimation()
        val callStarted = callController.startWakeWordCall()
        com.gotcha.telemetry.Telemetry.track(com.gotcha.telemetry.TelemetryEvents.wakeWord(callStarted))
        if (!callStarted) {
            // The call was refused before it began — no provider configured, no
            // API key, the mic grant gone. startCall() reports that through
            // onError() and leaves the state machine in IDLE, so the collector
            // that normally re-arms the listener never fires: a StateFlow that
            // does not change does not emit.
            //
            // Without this the wake word is dead until the ball is restarted,
            // and the failure looks permanent to the user — they fix the thing
            // the error told them to fix, say "Hey Gotcha" again, and nothing
            // happens. Re-arm here so the next attempt reaches the new config.
            maybeStartWakeWord()
        }
    }

    private fun maybeStartWakeWord() {
        val settings = settingsRepository.load()
        if (settings.wakeWordEnabled && settings.assistiveBallEnabled && hasMicPermission() &&
            settings.wakeWordListeningMode.allows(isScreenInteractive())
        ) {
            // A running detector skips its own start() (see WakeWordDetector),
            // so a live sensitivity change would otherwise never reach the
            // matcher. Stop first to force a rebuild whenever the threshold
            // needs to move, then re-arm with the fresh value.
            if (appliedWakeWordSensitivity != settings.wakeWordSensitivity &&
                wakeWordDetector.isRunning()
            ) {
                wakeWordDetector.pause()
            }
            appliedWakeWordSensitivity = settings.wakeWordSensitivity
            appliedWakeWordMode = settings.wakeWordListeningMode
            wakeWordDetector.start()
        } else {
            // Switched off, no mic grant, or the listening mode does not allow
            // the current screen state: give the models back.
            wakeWordDetector.release()
        }
    }

    /** Whether the display is on and usable. Defaults to true when unknown. */
    private fun isScreenInteractive(): Boolean {
        val powerManager = getSystemService(PowerManager::class.java) ?: return true
        return powerManager.isInteractive
    }

    /**
     * Screen on/off re-arm for the SCREEN_ON / SCREEN_OFF listening modes.
     * Registered once in [onCreate] and unregistered alongside the settings
     * watcher in [stopBall] and [onDestroy].
     */
    private fun registerScreenStateReceiver() {
        ContextCompat.registerReceiver(
            this,
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopBall()
                return START_NOT_STICKY
            }
            else -> {
                try {
                    startAsForeground()
                } catch (e: SecurityException) {
                    // Microphone-type foreground services need RECORD_AUDIO at
                    // start time (issue #148). The toggle and boot receiver
                    // check first, but a grant revoked between check and start
                    // must degrade to "ball off", never kill the app process.
                    android.util.Log.e("AssistiveBallService", "Ball needs microphone permission", e)
                    android.widget.Toast.makeText(
                        this,
                        getString(R.string.ball_microphone_permission_not_granted),
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                    stopBall()
                    return START_NOT_STICKY
                }
                overlay.show()
                _isRunning.value = true
                maybeStartWakeWord()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (instance === this) instance = null
        _isRunning.value = false
        wakeWordDetector.release()
        if (::settingsPrefs.isInitialized) {
            settingsPrefs.unregisterOnSharedPreferenceChangeListener(wakeWordSettingsWatcher)
        }
        runCatching { unregisterReceiver(screenStateReceiver) }
        callController.endCall()
        chatWindow.hide()
        screenCompanionPanel.dismiss()
        overlay.dismiss()
        screenCompanionController.stop()
        screenLensController.cancel()
        ttsEngine.shutdown()
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Call sessions are deleted when a call ends; anything still on disk is
     * left over from a crash or process kill, so clear it on startup.
     */
    private fun sweepOrphanedCalls() {
        scope.launch(Dispatchers.IO) {
            val repo = ChatHistoryRepository(applicationContext, "calls")
            repo.listSessions().forEach { repo.deleteSession(it.id) }
            try {
                File(CallSessionController.CALLS_WORKING_ROOT).deleteRecursively()
            } catch (_: Exception) { }
        }
    }

    private fun takeScreenshot() {
        scope.launch(Dispatchers.IO) {
            try {
                val service = GotchaAccessibilityService.instance
                if (service == null) {
                    withContext(
                        Dispatchers.Main
                    ) { overlay.showError(getString(R.string.ball_accessibility_service_not_available)) }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    overlay.hideChromeForCapture()
                    chatWindow.setVisibleForCapture(false)
                    screenCompanionPanel.setVisibleForCapture(false)
                }
                val bitmap = DisplayTintGuard.get(applicationContext).withTintSuspended {
                    delay(250L)
                    service.takeScreenshotBitmap() ?: run {
                        delay(800L)
                        service.takeScreenshotBitmap()
                    }
                }
                withContext(Dispatchers.Main) {
                    overlay.showChromeAfterCapture()
                    chatWindow.setVisibleForCapture(true)
                    screenCompanionPanel.setVisibleForCapture(true)
                }
                if (bitmap == null) {
                    withContext(
                        Dispatchers.Main
                    ) { overlay.showError(getString(R.string.ball_screenshot_failed_try_again)) }
                    return@launch
                }
                val timestamp = java.text.SimpleDateFormat(
                    "yyyyMMdd_HHmmss",
                    java.util.Locale.US
                ).format(java.util.Date())
                val fileName = "Screenshot_$timestamp.png"
                val location = com.gotcha.data.GotchaStorage.saveScreenshot(
                    applicationContext,
                    fileName,
                    bitmap
                )
                withContext(Dispatchers.Main) { overlay.showSuccess("Screenshot saved to $location") }
                bitmap.recycle()
            } catch (e: Throwable) {
                withContext(Dispatchers.Main) {
                    overlay.showChromeAfterCapture()
                    chatWindow.setVisibleForCapture(true)
                    screenCompanionPanel.setVisibleForCapture(true)
                    overlay.showError(
                        getString(R.string.ball_screenshot_error, HumanReadableError.format(e, stringLookup()))
                    )
                }
            }
        }
    }

    // ---- Lifecycle helpers ----

    private fun stopBall() {
        wakeWordDetector.release()
        if (::settingsPrefs.isInitialized) {
            settingsPrefs.unregisterOnSharedPreferenceChangeListener(wakeWordSettingsWatcher)
        }
        runCatching { unregisterReceiver(screenStateReceiver) }
        callController.endCall()
        chatWindow.hide()
        screenCompanionPanel.dismiss()
        settingsRepository.save(
            settingsRepository.load().copy(assistiveBallEnabled = false, wakeWordEnabled = false)
        )
        _isRunning.value = false
        overlay.dismiss()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startAsForeground() {
        createChannel()
        val tapIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.assistive_ball_content_description))
            .setContentText("Tap the ball for call controls. Long-press it to start a voice call.")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(tapIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        }
    }

    private fun createChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Assistive ball",
                    NotificationManager.IMPORTANCE_LOW
                ).apply { description = "Keeps the floating assistive ball running." }
            )
        }
    }

    companion object {
        /** Stored model label for Android-recognizer sessions (no model to choose). */
        private const val ANDROID_RECOGNIZER_MODEL = "android-speech-recognizer"

        const val ACTION_START = "com.gotcha.assistiveball.START"
        const val ACTION_STOP = "com.gotcha.assistiveball.STOP"

        private val _isRunning = MutableStateFlow(false)

        /** Live running state of the ball, so UI toggles can track hide gestures too. */
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
        private const val CHANNEL_ID = "assistive_ball"
        private const val NOTIFICATION_ID = 4711

        /** Cap on fetched page text handed to the LLM for link summarization. */
        private const val MAX_FETCH_CHARS = 12000

        /** `date|time|title` — see [calendarInsertIntent]. */
        private const val CALENDAR_PAYLOAD_FIELDS = 3
        private const val DEFAULT_EVENT_DURATION_MS = 60L * 60L * 1000L
        private const val DAY_MS = 24L * 60L * 60L * 1000L

        @Volatile
        var instance: AssistiveBallService? = null
            private set

        fun onProactiveEntitiesDiscovered(entities: List<DetectedEntity>, packageName: String? = null) {
            if (instance == null) return
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val currentService = instance ?: return@post
                val sessionItems = currentService.proactiveSessionManager.mergeEntities(entities, packageName)
                currentService.overlay.setProactiveSessionItems(sessionItems)
            }
        }

        fun startIntent(context: Context): Intent =
            Intent(context, AssistiveBallService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, AssistiveBallService::class.java).setAction(ACTION_STOP)
    }
}
