package com.gotcha.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.gotcha.R
import com.gotcha.data.SettingsRepository
import com.gotcha.ui.theme.OverlaySkin
import com.gotcha.ui.theme.Skins
import com.gotcha.ui.theme.animationsEnabled
import com.gotcha.ui.theme.overlaySkin
import io.noties.markwon.Markwon

class ScreenCompanionPanelOverlay(private val context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val markwon = Markwon.create(appContext)

    private val rotationWatcher = OverlayRotationWatcher(context) { _, _ -> handleScreenChanged() }

    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelShadowPad: Int = 0
    private var nextSessionId = 0L
    @Volatile
    private var activeSessionId = 0L
    private var shownSessionId = 0L

    /** Identifier for the currently open panel session, or `0L` when closed. */
    val currentSessionId: Long
        get() = activeSessionId
    private var responseTextView: TextView? = null
    private var inputEditText: EditText? = null
    private var micButton: TextView? = null
    private var micRingView: View? = null
    private var micRingDrawable: TranscribingRingDrawable? = null
    private var speakerButton: TextView? = null

    /** Sticky voice-transcription failure card; no timer, Retry/Cancel only. */
    private var voiceCard: LinearLayout? = null
    private var voiceCardText: TextView? = null
    private var voiceRetryBtn: TextView? = null
    private var voiceCancelBtn: TextView? = null
    private var voiceUsePartialBtn: TextView? = null

    /** Sticky TTS failure card kept independent of [voiceCard] so saved audio is never clobbered. */
    private var ttsCard: LinearLayout? = null
    private var ttsCardText: TextView? = null
    private var ttsRetryBtn: TextView? = null
    private var ttsSettingsBtn: TextView? = null
    private var ttsDismissBtn: TextView? = null
    private var ttsFailure: TtsCardContent? = null

    private data class TtsCardContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onDismiss: () -> Unit,
        val onOpenSettings: (() -> Unit)? = null
    )

    /** Sticky recoverable transcript waiting after a previous panel session closed. */
    private var pendingTranscriptCard: LinearLayout? = null
    private var pendingTranscriptText: TextView? = null
    private var pendingInsertBtn: TextView? = null
    private var pendingDismissBtn: TextView? = null
    private var pendingTranscript: PendingTranscriptContent? = null

    private data class PendingTranscriptContent(
        val text: String,
        val onInsert: () -> Unit,
        val onDismiss: () -> Unit
    )

    /**
     * The failure the card must show. Kept while the panel is closed so
     * reopening it doesn't lose a recording that is still waiting.
     */
    private var voiceFailure: VoiceCardContent? = null

    private data class VoiceCardContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onCancel: () -> Unit,
        val onUsePartial: (() -> Unit)? = null
    )

    var onDismiss: () -> Unit = {}
    var onSendInput: (text: String) -> Unit = {}

    /** Voice typing (STT): toggled by the mic icon. Host starts/stops recognition. */
    var onStartVoiceInput: () -> Unit = {}
    var onStopVoiceInput: () -> Unit = {}

    /** Read aloud (TTS): toggled by the speaker icon on the response block. */
    var onReadAloud: (text: String) -> Unit = {}
    var onStopReadAloud: () -> Unit = {}

    private var isListening = false
    private var isTranscribing = false
    private var isSpeaking = false

    /**
     * The skin the visible panel was built with. [setListening] and
     * [setSpeaking] fire long after [show] and need the same palette the rest
     * of the panel is wearing.
     */
    private var currentColors: OverlaySkin? = null

    private fun dp(value: Int): Int = (value * appContext.resources.displayMetrics.density).toInt()

    /**
     * The active skin, in View form. This panel used to paint itself `#CC1E1E1E`
     * with a `Color.CYAN` stroke — Deep Space, hardcoded, from before there was
     * more than one theme.
     */
    private fun skin(): OverlaySkin = overlaySkin(
        appContext,
        runCatching { SettingsRepository(appContext).load().skinId }
            .getOrDefault(Skins.OVERLAY_FALLBACK_ID)
    )

    fun setVisibleForCapture(visible: Boolean) {
        mainHandler.post {
            panelView?.visibility = if (visible) View.VISIBLE else View.GONE
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    @SuppressLint("ClickableViewAccessibility")
    fun show(initialPrompt: String, resultText: String? = null) {
        if (panelView != null) {
            try {
                windowManager.removeView(panelView)
            } catch (_: Exception) {}
            panelView = null
        }
        val sessionId = ++nextSessionId
        activeSessionId = sessionId
        shownSessionId = sessionId

        val colors = skin()
        currentColors = colors
        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            applyOverlayCard(colors, horizontalDp = 16, verticalDp = 16)
        }
        val shadowPad = (container.background as? OverlayCardDrawable)?.shadowPadPx ?: 0

        val headerLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleText = TextView(appContext).apply {
            text = context.getString(R.string.companion_panel_screen_companion)
            setTextColor(colors.onSurface)
            textSize = colors.titleSp
            typeface = Typeface.create(colors.sans, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val speakerBtn = TextView(appContext).apply {
            text = "🔊"
            setTextColor(colors.onSurfaceVariant)
            textSize = colors.titleSp
            contentDescription = appContext.getString(R.string.tts_panel_read_aloud)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener {
                // Speaking state is owned by the host service so a disabled/failed
                // request never flips the icon into a fake "speaking" state.
                if (isSpeaking) {
                    onStopReadAloud()
                } else {
                    onReadAloud(responseTextView?.text?.toString().orEmpty())
                }
            }
        }
        speakerButton = speakerBtn
        val closeButton = TextView(appContext).apply {
            text = "✕"
            setTextColor(colors.onSurfaceVariant)
            textSize = colors.titleSp
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setOnClickListener { dismiss() }
        }
        headerLayout.addView(titleText)
        headerLayout.addView(speakerBtn)
        headerLayout.addView(closeButton)
        container.addView(headerLayout)

        val scrollView = ScrollView(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val chatContainer = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        val promptView = TextView(appContext).apply {
            text = initialPrompt
            setTextColor(colors.onSurfaceVariant)
            textSize = colors.labelSp
            typeface = colors.sans
            setPadding(0, 0, 0, dp(8))
        }
        chatContainer.addView(promptView)

        responseTextView = TextView(appContext).apply {
            text = resultText ?: context.getString(R.string.companion_panel_thinking)
            setTextColor(colors.onSurface)
            textSize = colors.bodySp
            typeface = colors.sans
            setPadding(0, dp(8), 0, dp(16))
            // Ensure links are clickable
            movementMethod = android.text.method.LinkMovementMethod.getInstance()
        }
        chatContainer.addView(responseTextView)
        scrollView.addView(chatContainer)
        container.addView(scrollView)

        val chipsLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(12))
        }
        val copyChip = createChip(context.getString(R.string.action_copy)).apply {
            setOnClickListener {
                val text = responseTextView?.text?.toString()
                if (!text.isNullOrBlank()) {
                    val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Copied from Assistant", text))
                    android.widget.Toast.makeText(
                        appContext,
                        context.getString(R.string.action_copied),
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        val shareChip = createChip(context.getString(R.string.action_share)).apply {
            setOnClickListener {
                val text = responseTextView?.text?.toString()
                if (!text.isNullOrBlank()) {
                    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, text)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    val chooser = android.content.Intent.createChooser(intent, context.getString(R.string.action_share))
                    chooser.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(chooser)
                }
            }
        }
        chipsLayout.addView(copyChip)
        chipsLayout.addView(shareChip)
        container.addView(chipsLayout)

        val failureCard = buildVoiceFailureCard(colors)
        voiceCard = failureCard
        container.addView(failureCard)
        voiceFailure?.let { pending -> applyVoiceFailure(failureCard, pending) }

        val savedTranscriptCard = buildPendingTranscriptCard(colors)
        pendingTranscriptCard = savedTranscriptCard
        container.addView(savedTranscriptCard)
        pendingTranscript?.let { pending -> applyPendingTranscript(savedTranscriptCard, pending) }

        val speechFailureCard = buildTtsFailureCard(colors)
        ttsCard = speechFailureCard
        container.addView(speechFailureCard)
        ttsFailure?.let { pending -> applyTtsFailure(speechFailureCard, pending) }

        val inputLayout = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(colors.buttonBg)
            }
            setPadding(dp(12), dp(4), dp(4), dp(4))
        }

        val editText = EditText(appContext).apply {
            hint = context.getString(R.string.companion_panel_follow_up_hint)
            setHintTextColor(colors.onSurfaceVariant)
            setTextColor(colors.onSurface)
            typeface = colors.sans
            background = null
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            textSize = colors.labelSp
            maxLines = 3
        }
        inputEditText = editText

        val micContainer = FrameLayout(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(dp(MIC_SLOT_DP), dp(MIC_SLOT_DP))
        }
        val ringDrawable = TranscribingRingDrawable(
            color = colors.accent,
            animationsEnabled = { animationsEnabled(appContext) }
        )
        val ringView = View(appContext).apply {
            background = ringDrawable
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                val margin = dp(3)
                setMargins(margin, margin, margin, margin)
            }
        }
        micRingDrawable = ringDrawable
        micRingView = ringView

        val micBtn = TextView(appContext).apply {
            text = "🎤"
            setTextColor(colors.onSurfaceVariant)
            textSize = colors.titleSp
            gravity = Gravity.CENTER
            contentDescription = appContext.getString(R.string.chat_voice_input)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                if (isTranscribing) return@setOnClickListener
                if (isListening) {
                    onStopVoiceInput()
                    setListening(false)
                } else {
                    onStartVoiceInput()
                    setListening(true)
                }
            }
        }
        micButton = micBtn
        micContainer.addView(ringView)
        micContainer.addView(micBtn)
        applyMicState()

        val sendButton = Button(appContext).apply {
            text = context.getString(R.string.companion_panel_send)
            // Was Color.CYAN — Deep Space, from before there was a second theme.
            setTextColor(colors.accent)
            typeface = colors.sans
            background = null
            setOnClickListener {
                val input = editText.text.toString()
                if (input.isNotBlank()) {
                    onSendInput(input)
                    editText.text.clear()
                }
            }
        }
        inputLayout.addView(editText)
        inputLayout.addView(micContainer)
        inputLayout.addView(sendButton)
        container.addView(inputLayout)

        // Sized to the card plus the room its shadow needs, so the shadow is not
        // clipped to the window's square edge.
        val params = WindowManager.LayoutParams(
            0,
            0,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        panelShadowPad = shadowPad
        applyPanelSize(params)

        editText.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                try {
                    windowManager.updateViewLayout(container, params)
                } catch (_: Exception) {}
            }
            false
        }

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_OUTSIDE) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                try {
                    windowManager.updateViewLayout(container, params)
                } catch (_: Exception) {}
            }
            false
        }

        editText.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                try {
                    windowManager.updateViewLayout(container, params)
                } catch (_: Exception) {}
                true
            } else {
                false
            }
        }

        try {
            windowManager.addView(container, params)
            panelView = container
            panelParams = params
            rotationWatcher.start()
        } catch (_: Exception) {}
    }

    /**
     * Size the panel to the card it wants to be, or to the screen if that is
     * smaller.
     *
     * The panel is centred, so rotating never strands it — but it asked for a
     * flat 400dp of height, and a phone in landscape is only about 410dp tall.
     * The card overflowed top and bottom, taking the close button and the
     * input row off screen with it.
     */
    private fun applyPanelSize(params: WindowManager.LayoutParams) {
        val metrics = appContext.resources.displayMetrics
        val maxWidth = metrics.widthPixels - dp(SCREEN_MARGIN_DP) * 2
        val maxHeight = metrics.heightPixels - dp(SCREEN_MARGIN_DP) * 2
        params.width = (dp(PANEL_WIDTH_DP) + panelShadowPad * 2).coerceAtMost(maxWidth)
        params.height = (dp(PANEL_HEIGHT_DP) + panelShadowPad * 2).coerceAtMost(maxHeight)
    }

    private fun handleScreenChanged() {
        val view = panelView ?: return
        val params = panelParams ?: return
        applyPanelSize(params)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {}
    }

    private fun createChip(label: String): TextView {
        val colors = currentColors ?: skin()
        return TextView(appContext).apply {
            text = label
            setTextColor(colors.buttonText)
            textSize = colors.bodySp
            typeface = colors.sans
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(colors.buttonBg)
                setStroke(dp(1), colors.outline)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, dp(8), 0)
            }
        }
    }

    fun updateResponse(markdownText: String) {
        mainHandler.post {
            responseTextView?.let { tv ->
                markwon.setMarkdown(tv, markdownText)
            }
        }
    }

    /**
     * Append recognised speech to the follow-up input field only if [sessionId]
     * is still the open panel session. Always invokes [onAck] with `true` when
     * the text was inserted and `false` if the panel closed or changed session.
     */
    fun appendVoiceInputForSession(sessionId: Long, text: String, onAck: (delivered: Boolean) -> Unit) {
        if (text.isBlank() || sessionId == 0L || activeSessionId != sessionId) {
            onAck(false)
            return
        }
        mainHandler.post {
            val et = inputEditText
            if (panelView == null || activeSessionId != sessionId || et == null) {
                onAck(false)
                return@post
            }
            val existing = et.text?.toString().orEmpty()
            val joined = if (existing.isBlank()) text else "$existing $text"
            et.setText(joined)
            et.setSelection(joined.length)
            onAck(true)
        }
    }

    /**
     * Reflect STT listening state on the mic icon (tinted while active).
     *
     * Recording stays red in every skin, the way the call window's amber and
     * coral do: a colour that tells the user a microphone is open has to mean
     * the same thing whichever theme they picked.
     */
    fun setListening(listening: Boolean) {
        isListening = listening
        mainHandler.post { applyMicState() }
    }

    /** Reflect STT transcription-in-progress state with a spinning ring and disabled button. */
    fun setTranscribing(transcribing: Boolean) {
        isTranscribing = transcribing
        mainHandler.post { applyMicState() }
    }

    private fun applyMicState() {
        val btn = micButton ?: return
        val colors = currentColors
        val accent = colors?.accent ?: Color.WHITE
        val resting = colors?.onSurfaceVariant ?: Color.WHITE
        when {
            isTranscribing -> {
                btn.text = "🎤"
                btn.setTextColor(accent)
                btn.scaleX = 0.78f
                btn.scaleY = 0.78f
                btn.isEnabled = false
                btn.isClickable = false
                btn.contentDescription = appContext.getString(R.string.chat_voice_input)
                btn.stateDescription = appContext.getString(R.string.chat_transcribing)
                btn.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                micRingView?.visibility = View.VISIBLE
                micRingDrawable?.apply {
                    color = accent
                    active = true
                }
            }
            isListening -> {
                micRingDrawable?.active = false
                micRingView?.visibility = View.GONE
                btn.text = "⏺"
                btn.setTextColor(RECORDING_RED)
                btn.scaleX = 1f
                btn.scaleY = 1f
                btn.isEnabled = true
                btn.isClickable = true
                btn.contentDescription = appContext.getString(R.string.chat_stop_recording)
                btn.stateDescription = null
                btn.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            }
            else -> {
                micRingDrawable?.active = false
                micRingView?.visibility = View.GONE
                btn.text = "🎤"
                btn.setTextColor(resting)
                btn.scaleX = 1f
                btn.scaleY = 1f
                btn.isEnabled = true
                btn.isClickable = true
                btn.contentDescription = appContext.getString(R.string.chat_voice_input)
                btn.stateDescription = null
                btn.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            }
        }
    }

    /** Reflect TTS playback state on the speaker icon (tinted while speaking). */
    fun setSpeaking(speaking: Boolean) {
        isSpeaking = speaking
        mainHandler.post {
            speakerButton?.apply {
                text = if (speaking) "⏹" else "🔊"
                contentDescription = appContext.getString(
                    if (speaking) R.string.tts_panel_stop_reading else R.string.tts_panel_read_aloud
                )
                val resting = currentColors?.onSurfaceVariant ?: Color.WHITE
                setTextColor(if (speaking) currentColors?.accent ?: Color.WHITE else resting)
            }
        }
    }

    /** Shows a sticky TTS failure card inside the panel with Retry, optional Voice settings, and Dismiss. */
    fun showTtsFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onDismiss: () -> Unit,
        onOpenSettings: (() -> Unit)? = null
    ) {
        val content = TtsCardContent(message, canRetry, onRetry, onDismiss, onOpenSettings)
        mainHandler.post {
            ttsFailure = content
            val card = ttsCard ?: return@post
            applyTtsFailure(card, content)
        }
    }

    /** Removes the sticky TTS failure card. */
    fun hideTtsFailure() {
        mainHandler.post {
            ttsFailure = null
            ttsCard?.visibility = View.GONE
        }
    }

    private fun applyTtsFailure(card: LinearLayout, content: TtsCardContent) {
        ttsCardText?.text = content.message
        ttsRetryBtn?.apply {
            visibility = if (content.canRetry) View.VISIBLE else View.GONE
            setOnClickListener { content.onRetry() }
        }
        ttsSettingsBtn?.apply {
            val open = content.onOpenSettings
            visibility = if (open == null) View.GONE else View.VISIBLE
            setOnClickListener { open?.invoke() }
        }
        ttsDismissBtn?.setOnClickListener { content.onDismiss() }
        card.visibility = View.VISIBLE
    }

    private fun buildTtsFailureCard(colors: OverlaySkin): LinearLayout {
        val title = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFB4AB"))
            textSize = colors.labelSp
            typeface = Typeface.DEFAULT_BOLD
            setText(R.string.tts_error_title)
            setPadding(dp(10), dp(6), dp(10), 0)
        }
        val text = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = colors.sans
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val settings = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFD180"))
            textSize = colors.labelSp
            typeface = colors.sans
            setText(R.string.tts_action_voice_settings)
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val dismiss = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFB4AB"))
            textSize = colors.labelSp
            typeface = colors.sans
            setText(R.string.tts_action_dismiss)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val retry = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = Typeface.DEFAULT_BOLD
            setText(R.string.tts_action_retry)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val buttons = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(settings)
            addView(dismiss)
            addView(retry)
        }
        ttsCardText = text
        ttsRetryBtn = retry
        ttsSettingsBtn = settings
        ttsDismissBtn = dismiss
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(Color.parseColor("#F2181820"))
                setStroke(dp(1), Color.parseColor("#80E5544B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
            addView(title)
            addView(text)
            addView(buttons)
        }
    }

    /**
     * Shows the panel's sticky transcription failure. Unlike [com.gotcha.ui.AssistiveBallOverlay.showError]
     * this has no timeout: the recording is still on disk, so the card stays
     * until the user taps Retry or Cancel.
     */
    fun showVoiceFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onCancel: () -> Unit,
        onUsePartial: (() -> Unit)? = null
    ) {
        val content = VoiceCardContent(message, canRetry, onRetry, onCancel, onUsePartial)
        mainHandler.post {
            voiceFailure = content
            val card = voiceCard ?: return@post
            applyVoiceFailure(card, content)
        }
    }

    /** Shows a sticky recoverable voice note saved from a closed panel session. */
    fun showPendingTranscript(
        text: String,
        onInsert: () -> Unit,
        onDismiss: () -> Unit
    ) {
        val content = PendingTranscriptContent(text, onInsert, onDismiss)
        mainHandler.post {
            pendingTranscript = content
            val card = pendingTranscriptCard ?: return@post
            applyPendingTranscript(card, content)
        }
    }

    /** Removes the sticky recoverable voice note card. */
    fun hidePendingTranscript() {
        mainHandler.post {
            pendingTranscript = null
            pendingTranscriptCard?.visibility = View.GONE
        }
    }

    private fun applyPendingTranscript(card: LinearLayout, content: PendingTranscriptContent) {
        pendingTranscriptText?.text = content.text
        pendingInsertBtn?.setOnClickListener { content.onInsert() }
        pendingDismissBtn?.setOnClickListener { content.onDismiss() }
        card.visibility = View.VISIBLE
    }

    private fun buildPendingTranscriptCard(colors: OverlaySkin): LinearLayout {
        val title = TextView(appContext).apply {
            setTextColor(colors.accent)
            textSize = colors.labelSp
            typeface = Typeface.DEFAULT_BOLD
            setText(R.string.voice_saved_transcript_title)
            setPadding(dp(10), dp(6), dp(10), 0)
        }
        val text = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = colors.sans
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val dismiss = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFB4AB"))
            textSize = colors.labelSp
            typeface = colors.sans
            setText(R.string.tts_action_dismiss)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val insert = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = Typeface.DEFAULT_BOLD
            setText(R.string.voice_insert_transcript)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val buttons = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(dismiss)
            addView(insert)
        }
        pendingTranscriptText = text
        pendingInsertBtn = insert
        pendingDismissBtn = dismiss
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(Color.parseColor("#F2181820"))
                setStroke(dp(1), colors.outline)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
            addView(title)
            addView(text)
            addView(buttons)
        }
    }

    /** Removes the sticky voice card: a successful retry or an explicit cancel. */
    fun hideVoiceFailure() {
        mainHandler.post {
            voiceFailure = null
            voiceCard?.visibility = View.GONE
        }
    }

    private fun applyVoiceFailure(card: LinearLayout, content: VoiceCardContent) {
        voiceCardText?.text = content.message
        voiceRetryBtn?.apply {
            setText(if (content.canRetry) R.string.voice_retry else R.string.voice_try_again)
            setOnClickListener { content.onRetry() }
        }
        voiceUsePartialBtn?.apply {
            val usePartial = content.onUsePartial
            visibility = if (usePartial == null) View.GONE else View.VISIBLE
            setOnClickListener { usePartial?.invoke() }
        }
        voiceCancelBtn?.setOnClickListener { content.onCancel() }
        card.visibility = View.VISIBLE
    }

    private fun buildVoiceFailureCard(colors: OverlaySkin): LinearLayout {
        val text = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = colors.sans
            setPadding(dp(10), dp(6), dp(10), dp(2))
        }
        val retry = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = colors.labelSp
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val usePartial = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFD180"))
            textSize = colors.labelSp
            typeface = colors.sans
            setText(R.string.voice_use_partial)
            visibility = View.GONE
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val cancel = TextView(appContext).apply {
            setTextColor(Color.parseColor("#FFB4AB"))
            textSize = colors.labelSp
            typeface = colors.sans
            setText(R.string.voice_cancel)
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        val buttons = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(usePartial)
            addView(cancel)
            addView(retry)
        }
        voiceCardText = text
        voiceRetryBtn = retry
        voiceCancelBtn = cancel
        voiceUsePartialBtn = usePartial
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(Color.parseColor("#F2181820"))
                setStroke(dp(1), Color.parseColor("#80E5544B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
            addView(text)
            addView(buttons)
        }
    }

    fun dismiss() {
        val closingSession = shownSessionId
        activeSessionId = 0L
        mainHandler.post {
            if (closingSession != 0L && shownSessionId != closingSession) {
                return@post
            }
            rotationWatcher.stop()
            panelView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {}
            }
            panelView = null
            panelParams = null
            shownSessionId = 0L
            voiceCard = null
            voiceCardText = null
            voiceRetryBtn = null
            voiceCancelBtn = null
            voiceUsePartialBtn = null
            pendingTranscriptCard = null
            pendingTranscriptText = null
            pendingInsertBtn = null
            pendingDismissBtn = null
            ttsCard = null
            ttsCardText = null
            ttsRetryBtn = null
            ttsSettingsBtn = null
            ttsDismissBtn = null
            // voiceFailure, pendingTranscript, and isTranscribing are deliberately kept across dismiss/show.
            micRingDrawable?.stop()
            micRingDrawable = null
            micRingView = null
            inputEditText = null
            micButton = null
            speakerButton = null
            isListening = false
            isSpeaking = false
            currentColors = null
            onDismiss()
        }
    }

    private companion object {
        /** Semantic, not thematic: an open microphone is red in every skin. */
        val RECORDING_RED = Color.parseColor("#E23B3B")

        const val PANEL_WIDTH_DP = 320
        const val PANEL_HEIGHT_DP = 400
        const val MIC_SLOT_DP = 40

        /** Breathing room so the card never runs into the display edge. */
        const val SCREEN_MARGIN_DP = 16
    }
}
