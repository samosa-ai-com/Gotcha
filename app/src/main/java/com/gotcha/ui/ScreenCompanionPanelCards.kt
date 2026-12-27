package com.gotcha.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.gotcha.R
import com.gotcha.ui.theme.OverlaySkin

internal class ScreenCompanionPanelCards(
    private val appContext: Context,
    private val dp: (Int) -> Int
) {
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

    /** Sticky recoverable transcript waiting after a previous panel session closed. */
    private var pendingTranscriptCard: LinearLayout? = null
    private var pendingTranscriptText: TextView? = null
    private var pendingInsertBtn: TextView? = null
    private var pendingDismissBtn: TextView? = null
    private var pendingTranscript: PendingTranscriptContent? = null

    /**
     * The failure the card must show. Kept while the panel is closed so
     * reopening it doesn't lose a recording that is still waiting.
     */
    private var voiceFailure: VoiceCardContent? = null

    fun attachTo(container: LinearLayout, colors: OverlaySkin) {
        val failureCard = buildVoiceFailureCard(colors)
        voiceCard = failureCard
        container.addView(failureCard)
        voiceFailure?.let { applyVoiceFailure(failureCard, it) }

        val savedTranscriptCard = buildPendingTranscriptCard(colors)
        pendingTranscriptCard = savedTranscriptCard
        container.addView(savedTranscriptCard)
        pendingTranscript?.let { applyPendingTranscript(savedTranscriptCard, it) }

        val speechFailureCard = buildTtsFailureCard(colors)
        ttsCard = speechFailureCard
        container.addView(speechFailureCard)
        ttsFailure?.let { applyTtsFailure(speechFailureCard, it) }
    }

    /** Clears view references while keeping pending card state across dismiss/show. */
    fun detachViews() {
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
    }

    fun showTtsFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onDismiss: () -> Unit,
        onOpenSettings: (() -> Unit)?
    ) {
        val content = TtsCardContent(message, canRetry, onRetry, onDismiss, onOpenSettings)
        ttsFailure = content
        val card = ttsCard ?: return
        applyTtsFailure(card, content)
    }

    fun hideTtsFailure() {
        ttsFailure = null
        ttsCard?.visibility = View.GONE
    }

    fun showVoiceFailure(
        message: String,
        canRetry: Boolean,
        onRetry: () -> Unit,
        onCancel: () -> Unit,
        onUsePartial: (() -> Unit)?
    ) {
        val content = VoiceCardContent(message, canRetry, onRetry, onCancel, onUsePartial)
        voiceFailure = content
        val card = voiceCard ?: return
        applyVoiceFailure(card, content)
    }

    fun hideVoiceFailure() {
        voiceFailure = null
        voiceCard?.visibility = View.GONE
    }

    fun showPendingTranscript(text: String, onInsert: () -> Unit, onDismiss: () -> Unit) {
        val content = PendingTranscriptContent(text, onInsert, onDismiss)
        pendingTranscript = content
        val card = pendingTranscriptCard ?: return
        applyPendingTranscript(card, content)
    }

    fun hidePendingTranscript() {
        pendingTranscript = null
        pendingTranscriptCard?.visibility = View.GONE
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
        val title = cardLabel(colors, "#FFB4AB", bold = true).apply {
            setText(R.string.tts_error_title)
            setPadding(dp(10), dp(6), dp(10), 0)
        }
        val text = cardLabel(colors, "#FFFFFF", bold = false).apply {
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val settings = cardAction(colors, "#FFD180", bold = false).apply {
            setText(R.string.tts_action_voice_settings)
            visibility = View.GONE
        }
        val dismiss = cardAction(colors, "#FFB4AB", bold = false).apply {
            setText(R.string.tts_action_dismiss)
        }
        val retry = cardAction(colors, "#FFFFFF", bold = true).apply {
            setText(R.string.tts_action_retry)
        }
        ttsCardText = text
        ttsRetryBtn = retry
        ttsSettingsBtn = settings
        ttsDismissBtn = dismiss
        return cardContainer(colors, Color.parseColor("#80E5544B")).apply {
            addView(title)
            addView(text)
            addView(buttonRow(settings, dismiss, retry))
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
        val text = cardLabel(colors, "#FFFFFF", bold = false).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        val dismiss = cardAction(colors, "#FFB4AB", bold = false).apply {
            setText(R.string.tts_action_dismiss)
        }
        val insert = cardAction(colors, "#FFFFFF", bold = true).apply {
            setText(R.string.voice_insert_transcript)
        }
        pendingTranscriptText = text
        pendingInsertBtn = insert
        pendingDismissBtn = dismiss
        return cardContainer(colors, colors.outline).apply {
            addView(title)
            addView(text)
            addView(buttonRow(dismiss, insert))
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
        val text = cardLabel(colors, "#FFFFFF", bold = false).apply {
            setPadding(dp(10), dp(6), dp(10), dp(2))
        }
        val retry = cardAction(colors, "#FFFFFF", bold = true)
        val usePartial = cardAction(colors, "#FFD180", bold = false).apply {
            setText(R.string.voice_use_partial)
            visibility = View.GONE
        }
        val cancel = cardAction(colors, "#FFB4AB", bold = false).apply {
            setText(R.string.voice_cancel)
        }
        voiceCardText = text
        voiceRetryBtn = retry
        voiceCancelBtn = cancel
        voiceUsePartialBtn = usePartial
        return cardContainer(colors, Color.parseColor("#80E5544B")).apply {
            addView(text)
            addView(buttonRow(usePartial, cancel, retry))
        }
    }

    private fun cardLabel(colors: OverlaySkin, colorHex: String, bold: Boolean): TextView =
        TextView(appContext).apply {
            setTextColor(Color.parseColor(colorHex))
            textSize = colors.labelSp
            typeface = if (bold) Typeface.DEFAULT_BOLD else colors.sans
        }

    private fun cardAction(colors: OverlaySkin, colorHex: String, bold: Boolean): TextView =
        cardLabel(colors, colorHex, bold).apply {
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }

    private fun buttonRow(vararg views: View): LinearLayout = LinearLayout(appContext).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.END
        views.forEach(::addView)
    }

    private fun cardContainer(colors: OverlaySkin, strokeColor: Int): LinearLayout =
        LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(2), dp(2), dp(2), dp(2))
            background = GradientDrawable().apply {
                cornerRadius = dp(colors.buttonRadiusDp.toInt()).toFloat()
                setColor(Color.parseColor("#F2181820"))
                setStroke(dp(1), strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, dp(4), 0, dp(4)) }
        }

    private data class TtsCardContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onDismiss: () -> Unit,
        val onOpenSettings: (() -> Unit)? = null
    )

    private data class PendingTranscriptContent(
        val text: String,
        val onInsert: () -> Unit,
        val onDismiss: () -> Unit
    )

    private data class VoiceCardContent(
        val message: String,
        val canRetry: Boolean,
        val onRetry: () -> Unit,
        val onCancel: () -> Unit,
        val onUsePartial: (() -> Unit)? = null
    )
}
