package com.gotcha.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewPropertyAnimator
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.gotcha.R
import com.gotcha.data.SettingsRepository
import com.gotcha.service.CallState
import com.gotcha.ui.theme.Skins
import com.gotcha.ui.theme.animationsEnabled
import com.gotcha.ui.theme.overlaySkin
import kotlin.math.abs

/**
 * Two floating draggable glass buttons drawn over other apps during a voice
 * call. The left button changes emoji and behavior based on call state.
 * The right end-call button requires a 3-second hold (shown via an expanding
 * ring drawn as a separate [WindowManager] overlay) to fire — taps alone
 * are ignored.
 */
@Suppress("TooManyFunctions", "LargeClass")
class CallChatWindow(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val windowManager: WindowManager
        get() = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    var onStartMic: () -> Unit = {}
    var onStopMic: () -> Unit = {}
    var onInterrupt: () -> Unit = {}
    var onEndCall: () -> Unit = {}

    private val rotationWatcher = OverlayRotationWatcher(context) { previous, current ->
        handleScreenChanged(previous, current)
    }

    private var rootView: View? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var actionBtn: View? = null
    private var endBtn: View? = null
    private var endWrapper: View? = null
    private var statusPill: View? = null

    /** The horizontal button row (action + end), kept so touch hit-tests don't
     *  have to walk the root's children (the error label lives above it). */
    private var buttonsRow: LinearLayout? = null

    /** Transient error line shown above the buttons while an in-call error is fresh. */
    /**
     * Sticky voice-transcription failure card. Unlike [errorLabel] it has no
     * hide timer: it stays until the user taps Retry or Cancel, because the
     * recording it refers to is still on disk.
     */
    private var voiceCard: LinearLayout? = null
    private var voiceCardText: TextView? = null
    private var voiceRetryBtn: TextView? = null
    private var voiceCancelBtn: TextView? = null
    private var voiceUsePartialBtn: TextView? = null
    private var voiceCardOffset: Int = 0

    /** Sticky TTS failure card kept independent of [voiceCard] so a voice recording is never clobbered. */
    private var ttsCard: LinearLayout? = null
    private var ttsCardText: TextView? = null
    private var ttsRetryBtn: TextView? = null
    private var ttsDismissBtn: TextView? = null
    private var ttsCardOffset: Int = 0
    private var ttsFailure: TtsFailureContent? = null

    private data class TtsFailureContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onDismiss: () -> Unit
    )

    /**
     * The failure the card must show. Kept across [hide]/[show] — the window is
     * torn down between calls while the recording stays on disk — so a failure
     * raised before the buttons appear still shows when they do.
     */
    private var voiceFailure: VoiceFailureContent? = null

    private data class VoiceFailureContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onCancel: () -> Unit,
        val onUsePartial: (() -> Unit)? = null
    )

    private var errorLabel: TextView? = null
    private var errorAnimator: ViewPropertyAnimator? = null
    private val errorLabelHideRunnable = Runnable {
        val label = errorLabel ?: return@Runnable
        errorAnimator?.cancel()
        errorAnimator = label.animate()
            .alpha(0f)
            .translationY(label.translationY - dp(6f))
            .setDuration(200L)
            .setInterpolator(AccelerateDecelerateInterpolator())
            .withEndAction {
                label.visibility = View.GONE
            }
        errorAnimator?.start()
    }

    // Ring as a separate overlay window (not inside the layout)
    private var ringOverlayView: View? = null
    private var ringOverlayAnimator: ValueAnimator? = null

    // Action button ring overlay (static colored ring during tool execution)
    private var actionRingOverlayView: View? = null
    private var actionRingDrawable: RingDrawable? = null
    private var actionRingAnimator: ValueAnimator? = null
    private var actionBtnBg: GradientDrawable? = null
    private var currentRingColor: Int = 0

    // Glass backgrounds + state-driven animations
    private var glassAction: GlassButtonDrawable? = null
    private var glassEnd: GlassButtonDrawable? = null
    private var transcribingRingDrawable: TranscribingRingDrawable? = null
    private var breatheAnimator: ValueAnimator? = null
    private var swapAnimator: ValueAnimator? = null
    private var currentActionEmoji: String = ""
    private var currentActionTint: Int = Color.TRANSPARENT
    private var currentBreatheTag: String = ""
    private var entranceAnimating: Boolean = false

    private var currentState: CallState = CallState.IDLE

    /** When true, the mic action button is hidden (hands-free wake-word call). */
    private var handsFreeMode = false

    /** True while voice audio is being finalized or transcribed (including Retry). */
    private var isTranscribing = false

    // Drag state
    private var dragging = false
    private var startX = 0
    private var startY = 0
    private var touchDownRawX = 0f
    private var touchDownRawY = 0f

    // End-button long-press
    private var longPressFired = false
    private val endLongPressRunnable = Runnable {
        longPressFired = true
        removeRingOverlay()
        onEndCall()
    }

    fun show() {
        mainHandler.post {
            if (rootView != null) return@post
            val root = buildContainer()
            val params = layoutParams()
            try {
                windowManager.addView(root, params)
                rootView = root
                rootParams = params
                rotationWatcher.start()
                renderButtons()
                applyVoiceFailure()
                applyTtsFailure()
            } catch (_: Exception) {
                rootView = null
                rootParams = null
            }
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(endLongPressRunnable)
            mainHandler.removeCallbacks(errorLabelHideRunnable)
            errorAnimator?.cancel()
            errorAnimator = null
            rotationWatcher.stop()
            stopBreathe()
            transcribingRingDrawable?.stop()
            transcribingRingDrawable = null
            swapAnimator?.cancel()
            swapAnimator = null
            removeRingOverlay()
            removeActionRingOverlay()
            rootView?.let {
                try { windowManager.removeView(it) } catch (_: Exception) { }
            }
            rootView = null
            rootParams = null
            actionBtn = null
            endBtn = null
            endWrapper = null
            statusPill = null
            buttonsRow = null
            errorLabel = null
            voiceCard = null
            voiceCardText = null
            voiceRetryBtn = null
            voiceCancelBtn = null
            voiceUsePartialBtn = null
            voiceCardOffset = 0
            ttsCard = null
            ttsCardText = null
            ttsRetryBtn = null
            ttsDismissBtn = null
            ttsCardOffset = 0
        }
    }

    fun isShowing(): Boolean = rootView != null

    fun setVisibleForCapture(visible: Boolean) {
        mainHandler.post {
            rootView?.visibility = if (visible) View.VISIBLE else View.GONE
            if (!visible) removeRingOverlay()
        }
    }

    /** Update button emoji, visibility, and action from the current call state. */
    fun setState(state: CallState) {
        mainHandler.post {
            currentState = state
            renderButtons()
        }
    }

    /**
     * Hands-free (wake-word) calls have no push-to-talk — the mic opens itself
     * and startMic/stopMic are no-ops — so the mic button is suppressed and the
     * chat window only shows the End control.
     */
    fun setHandsFree(enabled: Boolean) {
        mainHandler.post {
            handsFreeMode = enabled
            renderButtons()
        }
    }

    /** Show an active transcribing spinner on the call mic button and disable taps while busy. */
    fun setTranscribing(transcribing: Boolean) {
        mainHandler.post {
            if (isTranscribing == transcribing) return@post
            isTranscribing = transcribing
            renderButtons()
        }
    }

    /**
     * Minimal in-call text error surface: a transient glass card floating above the
     * buttons so a failure stays visible even if the user isn't looking at the
     * overlay card. Auto-hides after [ERROR_LABEL_SHOW_MS]. No-op when the window
     * isn't showing (e.g. start-call failures that fire before the buttons appear).
     */
    fun showError(message: String) {
        mainHandler.post {
            if (rootView == null) return@post
            val label = errorLabel ?: return@post
            val row = buttonsRow ?: return@post

            mainHandler.removeCallbacks(errorLabelHideRunnable)
            errorAnimator?.cancel()

            val formatted = if (message.startsWith("⚠️") || message.startsWith("❌")) message else "⚠️  $message"
            label.text = formatted

            val widthSpec = View.MeasureSpec.makeMeasureSpec(dp(240f), View.MeasureSpec.AT_MOST)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            label.measure(widthSpec, heightSpec)

            val labelWidth = label.measuredWidth
            val labelHeight = label.measuredHeight
            val rowWidth = if (row.width > 0) row.width else dp(BTN_SIZE_DP * 2f + 22f)

            // The row no longer sits at the window origin: the status pill above
            // it shifts it down, and horizontal centering in the container shifts
            // it right. Anchor the label to the row's real position (the container
            // itself is at (0,0)), so it floats just above the buttons, clear of
            // the pill.
            val targetX = row.left + (rowWidth - labelWidth) / 2f
            val targetY = -(row.top + labelHeight.toFloat() + dp(8f))

            label.translationX = targetX

            val isAlreadyVisible = label.visibility == View.VISIBLE && label.alpha > 0f
            if (!isAlreadyVisible) {
                label.alpha = 0f
                label.translationY = targetY + dp(6f)
                label.visibility = View.VISIBLE
            }

            errorAnimator = label.animate()
                .alpha(1f)
                .translationY(targetY)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
            errorAnimator?.start()

            mainHandler.postDelayed(errorLabelHideRunnable, ERROR_LABEL_SHOW_MS)
        }
    }

    /**
     * Shows the sticky transcription failure above the buttons. There is no
     * timer: the card stays until [hideVoiceFailure], which the service calls
     * only when the recording is retried successfully or explicitly cancelled.
     */
    fun showVoiceFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onCancel: () -> Unit,
        onUsePartial: (() -> Unit)? = null
    ) {
        voiceFailure = VoiceFailureContent(message, canRetry, onRetry, onCancel, onUsePartial)
        mainHandler.post { applyVoiceFailure() }
    }

    /** Removes the sticky card; only a successful retry or an explicit cancel does. */
    fun hideVoiceFailure() {
        voiceFailure = null
        mainHandler.post {
            val card = voiceCard ?: return@post
            if (card.visibility != View.VISIBLE) return@post
            card.visibility = View.GONE
            val root = rootView
            val params = rootParams
            if (root != null && params != null && voiceCardOffset > 0) {
                params.y += voiceCardOffset
                voiceCardOffset = 0
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun applyVoiceFailure() {
        val root = rootView ?: return
        val params = rootParams ?: return
        val card = voiceCard ?: return
        val content = voiceFailure ?: return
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
        if (card.visibility == View.VISIBLE) return
        card.visibility = View.VISIBLE
        card.post {
            val height = card.height
            if (height > 0) {
                // Grow the window upwards so the buttons stay where the user's
                // thumb expects them.
                voiceCardOffset = height
                params.y = (params.y - height).coerceAtLeast(dp(4f))
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    /** Shows a sticky TTS failure card above the call buttons with optional Retry and Dismiss. */
    fun showTtsFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onDismiss: () -> Unit
    ) {
        ttsFailure = TtsFailureContent(message, canRetry, onRetry, onDismiss)
        mainHandler.post { applyTtsFailure() }
    }

    /** Hides the sticky TTS failure card. */
    fun hideTtsFailure() {
        ttsFailure = null
        mainHandler.post {
            val card = ttsCard ?: return@post
            if (card.visibility != View.VISIBLE) return@post
            card.visibility = View.GONE
            val root = rootView
            val params = rootParams
            if (root != null && params != null && ttsCardOffset > 0) {
                params.y += ttsCardOffset
                ttsCardOffset = 0
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun applyTtsFailure() {
        val root = rootView ?: return
        val params = rootParams ?: return
        val card = ttsCard ?: return
        val content = ttsFailure ?: return
        ttsCardText?.text = content.message
        ttsRetryBtn?.apply {
            visibility = if (content.canRetry) View.VISIBLE else View.GONE
            setOnClickListener { content.onRetry() }
        }
        ttsDismissBtn?.setOnClickListener { content.onDismiss() }
        if (card.visibility == View.VISIBLE) return
        card.visibility = View.VISIBLE
        card.post {
            val height = card.height
            if (height > 0 && card.visibility == View.VISIBLE && ttsCardOffset == 0) {
                ttsCardOffset = height
                params.y = (params.y - height).coerceAtLeast(dp(4f))
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun buildTtsCard(): LinearLayout {
        val density = appContext.resources.displayMetrics.density
        val title = TextView(appContext).apply {
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFB4AB"))
            setText(R.string.tts_error_title)
            setPadding(dp(10f), dp(6f), dp(10f), 0)
        }
        val text = TextView(appContext).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            maxWidth = dp(240f)
            setPadding(dp(10f), dp(2f), dp(10f), dp(2f))
        }
        val dismiss = TextView(appContext).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFB4AB"))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setText(R.string.tts_action_dismiss)
        }
        val retry = TextView(appContext).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setText(R.string.tts_action_retry)
        }
        val buttons = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(dismiss)
            addView(retry)
        }
        ttsCardText = text
        ttsRetryBtn = retry
        ttsDismissBtn = dismiss
        return LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.parseColor("#F2181820"))
                setStroke((1f * density).toInt(), Color.parseColor("#80E5544B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, (6 * density).toInt()) }
            addView(title)
            addView(text)
            addView(buttons)
        }
    }

    private fun buildVoiceCard(): LinearLayout {
        val density = appContext.resources.displayMetrics.density
        val text = TextView(appContext).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            maxWidth = dp(240f)
            setPadding(dp(10f), dp(6f), dp(10f), dp(2f))
        }
        val retry = TextView(appContext).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
        }
        val usePartial = TextView(appContext).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFD180"))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setText(R.string.voice_use_partial)
            visibility = View.GONE
        }
        val cancel = TextView(appContext).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFB4AB"))
            setPadding(dp(10f), dp(6f), dp(10f), dp(6f))
            setText(R.string.voice_cancel)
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
            setPadding(dp(2f), dp(2f), dp(2f), dp(2f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.parseColor("#F2181820"))
                setStroke((1f * density).toInt(), Color.parseColor("#80E5544B"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, (6 * density).toInt()) }
            addView(text)
            addView(buttons)
        }
    }

    // ---- Rendering ----

    /** (emoji, glass tint) for the action button in a given call state. */
    private fun actionAppearance(s: CallState): Pair<String, Int>? = when (s) {
        CallState.READY, CallState.WAITING_USER -> "\uD83C\uDFA4" to readyTint()
        CallState.LISTENING -> "\u23F9" to TINT_STOP
        CallState.THINKING, CallState.SPEAKING -> "\uD83D\uDED1" to TINT_INTERRUPT
        else -> null
    }

    private fun updateStatusPillAndRing(s: CallState) {
        val pill = statusPill as? TextView ?: return
        val activeTranscription = isTranscribing && s != CallState.IDLE && s != CallState.ENDING
        val (text, ringColor) = when {
            activeTranscription -> appContext.getString(R.string.chat_transcribing) to null
            s == CallState.STARTING -> appContext.getString(R.string.call_status_connecting) to Color.parseColor("#00E5FF")
            s == CallState.LISTENING -> appContext.getString(R.string.call_status_listening) to Color.parseColor("#00E5FF")
            s == CallState.THINKING -> appContext.getString(R.string.call_status_processing) to Color.parseColor("#7C4DFF")
            s == CallState.SPEAKING -> appContext.getString(R.string.call_status_replying) to Color.parseColor("#00E676")
            s == CallState.WAITING_USER -> appContext.getString(R.string.call_status_awaiting_input) to Color.parseColor("#FFD600")
            else -> null to null
        }
        if (text != null) {
            pill.text = text
            if (pill.visibility != View.VISIBLE) {
                if (animationsEnabled(appContext)) {
                    pill.alpha = 0f
                    pill.visibility = View.VISIBLE
                    pill.animate().alpha(1f).setDuration(200L).start()
                } else {
                    pill.alpha = 1f
                    pill.visibility = View.VISIBLE
                }
            }
        } else {
            if (pill.visibility == View.VISIBLE) {
                if (animationsEnabled(appContext)) {
                    pill.animate().alpha(0f).setDuration(160L).withEndAction {
                        pill.visibility = View.INVISIBLE
                    }.start()
                } else {
                    pill.alpha = 0f
                    pill.visibility = View.INVISIBLE
                }
            }
        }
        if (ringColor != null && actionBtn?.visibility == View.VISIBLE) {
            setActionRingColor(ringColor)
            mainHandler.post { followRootWithActionRing() }
        } else if (currentRingColor != 0 && (activeTranscription || s == CallState.READY || s == CallState.IDLE)) {
            setActionRingColor(null)
        }
    }

    @Suppress("SetTextI18n")
    private fun renderButtons() {
        val s = currentState
        val activeTranscription = isTranscribing && s != CallState.IDLE && s != CallState.ENDING
        updateStatusPillAndRing(s)
        val appearance = when {
            activeTranscription -> "\uD83C\uDFA4" to readyTint()
            handsFreeMode && (s == CallState.READY || s == CallState.WAITING_USER) -> null
            else -> actionAppearance(s)
        }
        val btn = actionBtn as? TextView
        if (appearance == null) {
            // Fade + shrink out, then hide.
            swapAnimator?.cancel()
            stopBreathe()
            transcribingRingDrawable?.active = false
            btn?.let { v ->
                applyActionAccessibility(v, s, activeTranscription = false)
                if (v.visibility == View.VISIBLE) {
                    if (animationsEnabled(appContext)) {
                        v.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f)
                            .setDuration(160L)
                            .setInterpolator(AccelerateDecelerateInterpolator())
                            .withEndAction { v.visibility = View.GONE }
                            .start()
                    } else {
                        v.visibility = View.GONE
                    }
                }
            }
        } else {
            val (emoji, tint) = appearance
            val firstShow = btn?.visibility != View.VISIBLE
            btn?.visibility = View.VISIBLE
            if (firstShow) {
                currentActionEmoji = emoji
                currentActionTint = tint
                btn?.text = emoji
                glassAction?.tintColor = tint
                animateEntrance(btn)
            } else if (emoji != currentActionEmoji) {
                animateSwap(btn, emoji, tint)
            }
            btn?.let { applyActionAccessibility(it, s, activeTranscription) }
            if (activeTranscription) {
                stopBreathe()
                transcribingRingDrawable?.apply {
                    color = readyTint()
                    active = true
                }
            } else {
                transcribingRingDrawable?.active = false
                startBreathe(s)
            }
        }
        // Smoothly fade the end button's active/dim state instead of snapping.
        val target = if (s != CallState.IDLE && s != CallState.ENDING) 1f else 0.28f
        endWrapper?.let { w ->
            if (animationsEnabled(appContext)) {
                w.animate().alpha(target).setDuration(220L)
                    .setInterpolator(AccelerateDecelerateInterpolator()).start()
            } else {
                w.alpha = target
            }
        }
    }

    private fun applyActionAccessibility(btn: TextView, state: CallState, activeTranscription: Boolean) {
        if (activeTranscription) {
            btn.isEnabled = false
            btn.contentDescription = appContext.getString(R.string.chat_voice_input)
            btn.stateDescription = appContext.getString(R.string.chat_transcribing)
            btn.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        } else {
            btn.isEnabled = true
            btn.stateDescription = null
            btn.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            btn.contentDescription = when (state) {
                CallState.LISTENING -> appContext.getString(R.string.chat_stop_recording)
                CallState.READY, CallState.WAITING_USER -> appContext.getString(R.string.chat_voice_input)
                else -> null
            }
        }
    }

    /** Pop-in entrance: overshoot scale + fade from a small transparent state. */
    private fun animateEntrance(btn: TextView?) {
        val v = btn ?: return
        if (!animationsEnabled(appContext)) {
            entranceAnimating = false
            v.alpha = 1f
            v.scaleX = 1f
            v.scaleY = 1f
            return
        }
        entranceAnimating = true
        v.alpha = 0f
        v.scaleX = 0.4f
        v.scaleY = 0.4f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(360L)
            .setInterpolator(OvershootInterpolator(2.4f))
            .withEndAction { entranceAnimating = false }
            .start()
    }

    /**
     * Animated emoji swap: shrink the current glyph away, switch text and glass
     * tint at the low point, then overshoot back \u2014 with the tint crossfading
     * across the whole motion so state changes read as one fluid gesture.
     */
    private fun animateSwap(btn: TextView?, emoji: String, tint: Int) {
        val v = btn ?: return
        swapAnimator?.cancel()
        val fromTint = currentActionTint
        currentActionEmoji = emoji
        currentActionTint = tint
        if (!animationsEnabled(appContext)) {
            v.text = emoji
            v.scaleX = 1f
            v.scaleY = 1f
            v.rotation = 0f
            glassAction?.tintColor = tint
            return
        }
        var switched = false
        swapAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                // Scale dips to 0.55 at the midpoint, overshoots to ~1.08, settles.
                val scale = when {
                    p < 0.5f -> 1f - 0.45f * (p / 0.5f)
                    else -> {
                        val t = (p - 0.5f) / 0.5f
                        0.55f + 0.53f * t * t * (3f - 2f * t) - 0.08f * t
                    }
                }
                v.scaleX = scale
                v.scaleY = scale
                // Rotate a touch through the swap for life.
                v.rotation = (1f - kotlin.math.abs(0.5f - p) * 2f) * 12f
                glassAction?.tintColor = ColorUtils.blendARGB(fromTint, tint, p)
                if (!switched && p >= 0.5f) {
                    switched = true
                    v.text = emoji
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.rotation = 0f
                    glassAction?.tintColor = tint
                }
            })
            start()
        }
    }

    /**
     * Breathing glow that conveys agent state: a slow, calm pulse while waiting
     * for the user (READY / WAITING_USER), and a faster, stronger pulse while
     * the agent is actively listening / thinking / speaking.
     */
    private fun startBreathe(s: CallState) {
        if (!animationsEnabled(appContext)) {
            stopBreathe()
            return
        }
        val active = s == CallState.LISTENING || s == CallState.THINKING || s == CallState.SPEAKING
        val period = if (active) 1100L else 2600L
        val peak = if (active) 1f else 0.5f
        // Restart only if the cadence changed, so a steady state keeps its phase.
        val tag = "$period|$peak"
        if (breatheAnimator?.isRunning == true && currentBreatheTag == tag) return
        currentBreatheTag = tag
        breatheAnimator?.cancel()
        val glass = glassAction ?: return
        breatheAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = period
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                val g = 0.12f + (peak - 0.12f) * p
                glass.glow = g
                // Gentle scale swell synced to the glow, skipped mid-swap/entrance.
                if (swapAnimator?.isRunning != true && !entranceAnimating) {
                    val sc = 1f + 0.05f * p * (if (active) 1f else 0.6f)
                    actionBtn?.scaleX = sc
                    actionBtn?.scaleY = sc
                }
            }
            start()
        }
    }

    private fun stopBreathe() {
        breatheAnimator?.cancel()
        breatheAnimator = null
        currentBreatheTag = ""
        glassAction?.glow = 0f
    }

    // ---- Container ----

    private fun buildContainer(): View {
        val density = appContext.resources.displayMetrics.density
        val btnSize = (BTN_SIZE_DP * density).toInt()

        actionBtn = glassButton("\uD83C\uDFA4", btnSize, isEnd = false)
        endBtn = glassButton("\uD83D\uDCDE", btnSize, isEnd = true)

        // Simple FrameLayout wrapper — just the end button size (44dp).
        // No ring inside the layout; the ring appears as a separate overlay.
        val wrapper = FrameLayout(appContext).apply {
            layoutParams = LinearLayout.LayoutParams(btnSize, btnSize)
        }
        endBtn!!.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        wrapper.addView(endBtn!!)
        endWrapper = wrapper

        val row = LinearLayout(appContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
        }
        actionBtn?.let { row.addView(it) }
        (actionBtn?.layoutParams as? LinearLayout.LayoutParams)?.setMargins(0, 0, (6 * density).toInt(), 0)
        row.addView(wrapper)
        buttonsRow = row

        val pill = TextView(appContext).apply {
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16f * density
                setColor(ColorUtils.setAlphaComponent(Color.BLACK, 175))
                setStroke((1 * density).toInt(), ColorUtils.setAlphaComponent(Color.WHITE, 45))
            }
            visibility = View.INVISIBLE
        }
        statusPill = pill

        val card = buildVoiceCard()
        voiceCard = card
        val speechCard = buildTtsCard()
        ttsCard = speechCard

        val container = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnTouchListener(containerTouchListener())
            addView(speechCard)
            addView(card)
            addView(pill)
            (pill.layoutParams as? LinearLayout.LayoutParams)?.setMargins(0, 0, 0, (6 * density).toInt())
            addView(row)
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                followRootWithActionRing()
            }
        }

        errorLabel = TextView(appContext).apply {
            visibility = View.GONE
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            maxWidth = dp(240f)
            setPadding(dp(12f), dp(7f), dp(12f), dp(7f))
            setShadowLayer(4f * density, 0f, 1f * density, Color.parseColor("#80000000"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(Color.parseColor("#E6181820"))
                setStroke((1f * density).toInt(), Color.parseColor("#40E5544B"))
            }
        }

        // FrameLayout wrapper: the pill + buttons stay in a vertical container at
        // origin (0,0), while errorLabel floats above the buttons via negative
        // translationY. clipChildren = false allows errorLabel to draw cleanly
        // outside the window bounds without shifting hit-test coordinates or
        // dragging the control.
        return FrameLayout(appContext).apply {
            clipChildren = false
            clipToPadding = false
            addView(
                container,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
            addView(
                errorLabel,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun glassButton(emoji: String, size: Int, isEnd: Boolean): View {
        val density = appContext.resources.displayMetrics.density
        val glass = GlassButtonDrawable(if (isEnd) TINT_END else readyTint()).apply {
            fillAlpha = if (isEnd) 120 else 105
        }
        if (isEnd) glassEnd = glass else glassAction = glass

        // Tool-execution tint overlay (transparent until setActionRingColor drives
        // it). Kept as a separate oval GradientDrawable so existing setColor /
        // setAlpha behavior is unchanged; layered above the glass base. Inset so
        // it aligns with the (inset) translucent sphere, not the square bounds.
        val inset = (size * 0.14f).toInt()
        val toolTint = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
        }
        val layers = if (isEnd) {
            arrayOf<android.graphics.drawable.Drawable>(glass, toolTint)
        } else {
            val transcribingRing = TranscribingRingDrawable(
                color = readyTint(),
                animationsEnabled = { animationsEnabled(appContext) }
            ).also { transcribingRingDrawable = it }
            arrayOf<android.graphics.drawable.Drawable>(glass, toolTint, transcribingRing)
        }
        val background = android.graphics.drawable.LayerDrawable(layers).apply {
            setLayerInset(1, inset, inset, inset, inset)
            if (!isEnd) setLayerInset(2, inset, inset, inset, inset)
        }

        return TextView(appContext).apply {
            text = emoji
            textSize = 19f
            gravity = Gravity.CENTER
            setIncludeFontPadding(false)
            translationY = -1.5f * density
            setTextColor(Color.WHITE)
            // Soft circular glow behind the glyph (not clipped → no square edge).
            setShadowLayer(6f * density, 0f, 1f * density, Color.parseColor("#66000000"))
            this.background = background
            layoutParams = LinearLayout.LayoutParams(size, size)
        }.also { if (!isEnd) actionBtnBg = toolTint }
    }

    // ---- Ring as a separate overlay ----

    private fun startEndRingAnimation() {
        removeRingOverlay()
        val density = appContext.resources.displayMetrics.density
        val ringSize = dp(BTN_SIZE_DP * 3.5f)
        val drawable = RingDrawable()
        val view = View(appContext).apply { background = drawable }

        val (cx, cy) = buttonCenterOnScreen(endWrapper, isEndButton = true)

        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val params = WindowManager.LayoutParams(
            ringSize,
            ringSize,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = cx - ringSize / 2
            y = cy - ringSize / 2
        }
        try {
            windowManager.addView(view, params)
            ringOverlayView = view

            val btnSizeDp = dp(BTN_SIZE_DP.toFloat())
            val minRadius = btnSizeDp * 0.50f
            val maxRadius = btnSizeDp * 1.60f
            val strokePx = 2.5f * density
            val fillBase = Color.parseColor("#FF6B6B")
            val strokeBase = Color.parseColor("#FF6B6B")

            ringOverlayAnimator?.cancel()
            ringOverlayAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = END_LONG_PRESS_MS
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { anim ->
                    val p = anim.animatedValue as Float
                    drawable.ringRadius = minRadius + (maxRadius - minRadius) * p
                    drawable.strokeWidth = strokePx
                    drawable.strokeColor = ColorUtils.setAlphaComponent(
                        strokeBase,
                        ((1f - p * 0.6f) * 255).toInt()
                    )
                    drawable.fillColor = ColorUtils.setAlphaComponent(
                        fillBase,
                        ((0.22f * (1f - p)) * 255).toInt()
                    )
                }
                start()
            }
        } catch (_: Exception) {
            ringOverlayView = null
        }
    }

    /** Show or hide the action ring with aura glow. */
    fun setActionRingColor(color: Int?) {
        mainHandler.post {
            if (color == null) {
                removeActionRingOverlay()
                return@post
            }
            currentRingColor = color
            val (cx, cy) = buttonCenterOnScreen(actionBtn, isEndButton = false)
            val density = appContext.resources.displayMetrics.density
            val btnPx = (BTN_SIZE_DP * density).toInt()

            if (actionRingOverlayView != null) {
                actionRingDrawable?.strokeColor = color
                actionRingDrawable?.auraColor = color
                startActionRingWave(color)
                return@post
            }

            // Window must be big enough to hold the largest aura the wave /
            // breathe reaches (radius up to ~btnPx * 2.24), otherwise the round
            // glow gets clipped to the window's square edge. Sized generously
            // and centered; it's transparent and non-touchable so this is free.
            val ringSize = (BTN_SIZE_DP * 5f * density).toInt()
            val drawable = RingDrawable().apply {
                ringRadius = 0f
                strokeWidth = 2.5f * density
                strokeColor = ColorUtils.setAlphaComponent(color, 0)
                fillColor = android.graphics.Color.TRANSPARENT
                auraColor = color
                auraRadius = btnPx * 1.4f
                auraIntensity = 0f
            }
            actionRingDrawable = drawable

            val view = View(appContext).apply { background = drawable }
            val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            val params = WindowManager.LayoutParams(
                ringSize,
                ringSize,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = cx - ringSize / 2
                y = cy - ringSize / 2
            }
            try {
                windowManager.addView(view, params)
                actionRingOverlayView = view
                startActionRingWave(color)
            } catch (_: Exception) {
                actionRingOverlayView = null
            }
        }
    }

    /**
     * Wave intro: aura explodes outward like a shockwave, ring appears at
     * peak and settles, button background lights up.
     */
    private fun startActionRingWave(color: Int) {
        actionRingAnimator?.cancel()
        val drawable = actionRingDrawable ?: return
        val density = appContext.resources.displayMetrics.density
        val btnPx = (BTN_SIZE_DP * density).toInt()
        val baseRadius = btnPx * 0.65f
        val baseStroke = 2.5f * density
        val bg = actionBtnBg

        // Reset button background to ring color (fully transparent → fade in)
        bg?.setColor(color)
        bg?.setAlpha(0)

        val wave = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 800L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float

                // Aura: expand from zero, overshoot, settle
                val auraScale: Float = when {
                    p < 0.35f -> {
                        val t = p / 0.35f
                        0f + 1.6f * t * t * (3f - 2f * t)
                    }
                    p < 0.60f -> {
                        val t = (p - 0.35f) / 0.25f
                        1.6f - (1.6f - 1.2f) * t * t
                    }
                    else -> {
                        val t = (p - 0.60f) / 0.4f
                        1.2f + (1.05f - 1.2f) * t
                    }
                }
                drawable.auraRadius = btnPx * 1.4f * auraScale

                // Aura intensity: fade in, peak at mid-wave, settle
                val auraIntensity: Float = when {
                    p < 0.20f -> p / 0.20f * 0.25f
                    p < 0.40f -> 0.25f + (0.55f - 0.25f) * ((p - 0.20f) / 0.20f)
                    p < 0.65f -> 0.55f - (0.55f - 0.30f) * ((p - 0.40f) / 0.25f)
                    else -> 0.30f * (1f - (p - 0.65f) / 0.35f * 0.5f)
                }
                drawable.auraIntensity = auraIntensity

                // Ring: appears after aura starts, ripples
                val ringScale: Float = when {
                    p < 0.15f -> 0f
                    p < 0.50f -> {
                        val t = (p - 0.15f) / 0.35f
                        0.2f + (1.35f - 0.2f) * t * t * (3f - 2f * t)
                    }
                    p < 0.75f -> {
                        val t = (p - 0.50f) / 0.25f
                        1.35f - (1.35f - 0.88f) * t * t
                    }
                    else -> {
                        val t = (p - 0.75f) / 0.25f
                        0.88f + (1f - 0.88f) * t * t * (3f - 2f * t)
                    }
                }
                drawable.ringRadius = if (ringScale > 0f) baseRadius * ringScale else 0f

                // Stroke: flash at peak ring expansion
                val strokeScale: Float = when {
                    p < 0.30f -> 0f
                    p < 0.42f -> ((p - 0.30f) / 0.12f) * 2.5f + 1f
                    p < 0.55f -> 3.5f - (3.5f - 1f) * ((p - 0.42f) / 0.13f)
                    else -> 1f
                }
                drawable.strokeWidth = if (strokeScale > 0f) baseStroke * strokeScale else 0f

                // Ring alpha: fade in after aura
                val ringAlpha: Float = when {
                    p < 0.20f -> 0f
                    p < 0.35f -> (p - 0.20f) / 0.15f
                    else -> 1f
                }
                drawable.strokeColor = ColorUtils.setAlphaComponent(
                    color, (ringAlpha * 255).toInt()
                )

                // Button background: fade in alongside aura
                val bgAlpha = (auraIntensity * 50).toInt().coerceIn(0, 50)
                bg?.setAlpha(bgAlpha)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    startActionRingBreathe(color)
                }
            })
            start()
        }
        actionRingAnimator = wave
    }

    /**
     * Aura breathe: ring alpha and aura radius pulse in shifted phases,
     * button background follows the aura.
     */
    private fun startActionRingBreathe(color: Int) {
        val drawable = actionRingDrawable ?: return
        val baseRadius = drawable.ringRadius
        val bg = actionBtnBg

        drawable.auraRadius = baseRadius * 1.6f

        val breathe = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3000L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float

                // Ring alpha: 60% → 100% → 60%
                val ringP = 0.6f + 0.4f * p
                drawable.strokeColor = ColorUtils.setAlphaComponent(
                    color, (ringP * 255).toInt()
                )

                // Aura intensity: 15% → 35% → 15% (shifted peak for organic feel)
                val auraP = 0.12f + 0.25f * p
                drawable.auraIntensity = auraP

                // Aura radius: subtle pulse
                val auraR = 1.55f + 0.15f * p
                drawable.auraRadius = baseRadius * auraR

                // Button background: 10 → 30 alpha, follows aura
                val bgAlpha = (10 + 20 * p).toInt().coerceIn(0, 50)
                bg?.setAlpha(bgAlpha)
            }
            start()
        }
        actionRingAnimator = breathe
    }

    private fun removeActionRingOverlay() {
        actionRingAnimator?.cancel()
        actionRingAnimator = null
        actionBtnBg?.setAlpha(0)
        actionRingOverlayView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) { }
            actionRingOverlayView = null
            actionRingDrawable = null
        }
    }

    private fun removeRingOverlay() {
        ringOverlayAnimator?.cancel()
        ringOverlayAnimator = null
        ringOverlayView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) { }
            ringOverlayView = null
        }
    }

    // ---- Touch handling ----

    private fun isTouchOnEndWrapper(x: Float, y: Float): Boolean {
        val w = endWrapper ?: return false
        val row = w.parent as? View ?: return false
        val left = row.left + w.left
        val right = row.left + w.right
        val top = row.top + w.top
        val bottom = row.top + w.bottom
        return x >= left && x <= right && y >= top && y <= bottom
    }

    private fun handleActionUp(x: Float, y: Float) {
        val btn = actionBtn ?: return
        if (btn.visibility != View.VISIBLE) return
        val row = btn.parent as? View ?: return
        val left = row.left + btn.left
        val right = row.left + btn.right
        val top = row.top + btn.top
        val bottom = row.top + btn.bottom
        if (x >= left && x <= right && y >= top && y <= bottom) {
            performMicAction()
        }
    }

    /** Fire the action bound to the mic button for the current call state. */
    private fun performMicAction() {
        if (isTranscribing) return
        when (currentState) {
            CallState.READY, CallState.WAITING_USER -> if (!handsFreeMode) onStartMic()
            CallState.LISTENING -> onStopMic()
            CallState.THINKING, CallState.SPEAKING -> onInterrupt()
            else -> { /* no-op when hidden */ }
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun containerTouchListener() = View.OnTouchListener { _, event ->
        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                startX = rootParams?.x ?: 0
                startY = rootParams?.y ?: 0
                touchDownRawX = event.rawX
                touchDownRawY = event.rawY
                dragging = false
                longPressFired = false

                if (isTouchOnEndWrapper(event.x, event.y) && endWrapper?.alpha != 0.25f) {
                    mainHandler.postDelayed(endLongPressRunnable, END_LONG_PRESS_MS)
                    startEndRingAnimation()
                }
                true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.rawX - touchDownRawX).toInt()
                val dy = (event.rawY - touchDownRawY).toInt()
                if (!dragging && !longPressFired && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                    mainHandler.removeCallbacks(endLongPressRunnable)
                    removeRingOverlay()
                }
                if (dragging) {
                    rootParams?.let { p ->
                        p.x = startX + dx
                        p.y = startY + dy
                        try {
                            windowManager.updateViewLayout(rootView, p)
                        } catch (_: Exception) { }
                    }
                    // The ring is its own window and does not come along.
                    followRootWithActionRing()
                }
                true
            }
            MotionEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(endLongPressRunnable)
                removeRingOverlay()
                if (dragging) {
                    // Nothing else stops a drag from parking the end-call
                    // button past the edge of the display, which during a call
                    // is the one control that has to stay reachable.
                    rootParams?.let { p ->
                        rootView?.let { v ->
                            clampIntoBounds(p, v)
                            try {
                                windowManager.updateViewLayout(v, p)
                            } catch (_: Exception) { }
                        }
                    }
                    followRootWithActionRing()
                } else if (!longPressFired) {
                    handleActionUp(event.x, event.y)
                }
                longPressFired = false
                true
            }
            MotionEvent.ACTION_CANCEL -> {
                mainHandler.removeCallbacks(endLongPressRunnable)
                removeRingOverlay()
                true
            }
            else -> false
        }
    }

    // ---- Layout ----

    /**
     * Put the buttons back on screen after the display changes shape.
     *
     * They open anchored to the bottom-right corner and can be dragged
     * anywhere from there, all in raw pixels against the display. Rotating
     * leaves both cases stranded: the resting position alone is roughly
     * (width - 120dp, height - 120dp), which in the other orientation is well
     * past two of the four edges.
     */
    private fun handleScreenChanged(previous: Size, current: Size) {
        val view = rootView ?: return
        val params = rootParams ?: return

        // Mid-press ring: the finger that started it is on an edge that moved.
        removeRingOverlay()

        params.x = remapAcrossScreen(params.x, previous.width, current.width)
        params.y = remapAcrossScreen(params.y, previous.height, current.height)
        clampIntoBounds(params, view)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) { }
        followRootWithActionRing()
    }

    /**
     * Keep the whole control on the display.
     *
     * FLAG_LAYOUT_NO_LIMITS lets the window sit off the edge, which is what
     * makes the ring overlays possible; it also means nothing stops the
     * buttons from ending up somewhere unreachable.
     */
    private fun clampIntoBounds(params: WindowManager.LayoutParams, view: View) {
        val metrics = appContext.resources.displayMetrics
        // A window added this frame has not been measured yet; the resting
        // size is a good enough floor to clamp against until it has.
        val width = if (view.width > 0) view.width else dp(BTN_SIZE_DP * 2f + 32f)
        val height = if (view.height > 0) view.height else dp(BTN_SIZE_DP.toFloat())
        params.x = params.x.coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (metrics.heightPixels - height).coerceAtLeast(0))
    }

    /**
     * Move the action ring back onto the button it belongs to. It is its own
     * window — sized for an aura that a button-sized window would clip — so it
     * does not travel with the root on its own.
     */
    private fun followRootWithActionRing() {
        val view = actionRingOverlayView ?: return
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        val (cx, cy) = buttonCenterOnScreen(actionBtn, isEndButton = false)
        params.x = cx - params.width / 2
        params.y = cy - params.height / 2
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) { }
    }

    private fun buttonCenterOnScreen(targetView: View?, isEndButton: Boolean = false): Pair<Int, Int> {
        val density = appContext.resources.displayMetrics.density
        val paddingPx = (8 * density).toInt()
        val marginPx = (6 * density).toInt()
        val btnPx = (BTN_SIZE_DP * density).toInt()
        val rootX = rootParams?.x ?: 0
        val rootY = rootParams?.y ?: 0

        val v = targetView ?: return if (isEndButton) {
            (rootX + paddingPx + btnPx + marginPx + btnPx / 2) to (rootY + btnPx / 2)
        } else {
            (rootX + paddingPx + btnPx / 2) to (rootY + btnPx / 2)
        }

        val row = v.parent as? View
        val rowLeft = row?.left ?: paddingPx
        val rowTop = row?.top ?: 0

        val vWidth = if (v.width > 0) v.width else btnPx
        val vHeight = if (v.height > 0) v.height else btnPx

        val cx = rootX + rowLeft + v.left + vWidth / 2
        val cy = rootY + rowTop + v.top + vHeight / 2
        return cx to cy
    }

    private fun layoutParams(): WindowManager.LayoutParams {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val metrics = appContext.resources.displayMetrics
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = metrics.widthPixels - dp(BTN_SIZE_DP * 2f + 32f)
            y = metrics.heightPixels - dp(120f)
        }
    }

    private fun dp(value: Float): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    /** The resting mic tint, taken from whichever skin is on. */
    private fun readyTint(): Int = overlaySkin(
        appContext,
        runCatching { SettingsRepository(appContext).load().skinId }
            .getOrDefault(Skins.OVERLAY_FALLBACK_ID)
    ).accent

    private companion object {
        const val BTN_SIZE_DP = 44
        const val END_LONG_PRESS_MS = 2000L

        /** How long the transient in-call error line stays above the buttons. */
        const val ERROR_LABEL_SHOW_MS = 4000L

        // Glass tints per action state. Three of these are semantic and stay
        // fixed: amber, coral and red have to keep meaning the same thing in
        // every theme, the way the context meter's warning colour does. Only
        // the resting state follows the skin — see [readyTint].
        val TINT_STOP = Color.parseColor("#E8A13A") // amber — listening / stop
        val TINT_INTERRUPT = Color.parseColor("#E5544B") // coral — interrupt
        val TINT_END = Color.parseColor("#E23B3B") // red — end call
    }
}
