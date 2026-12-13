package com.gotcha.tools

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The most recent install outcome, so the UI can react to a broadcast that arrived while no
 * screen was listening. Kept in memory: it is a notification, not durable state.
 */
internal object CompanionInstalls {

    enum class Outcome { SUCCESS, FAILED }

    data class Notice(val outcome: Outcome, val reason: String?, val at: Long)

    private const val NOTICE_LIFETIME_MS = 5L * 60 * 1000
    private val pending = MutableStateFlow<Notice?>(null)
    val notices = pending.asStateFlow()

    @Synchronized
    fun publish(outcome: Outcome, reason: String? = null) {
        val notice = Notice(outcome, reason, System.currentTimeMillis())
        pending.value = notice
        Handler(Looper.getMainLooper()).postDelayed({ consume(notice) }, NOTICE_LIFETIME_MS)
    }

    /** Consume only the notice that caused the refresh; a newer broadcast stays visible. */
    @Synchronized
    fun consume(notice: Notice): Notice? {
        if (pending.value !== notice) return null
        pending.value = null
        return notice.takeIf { System.currentTimeMillis() - it.at < NOTICE_LIFETIME_MS }
    }

    @Synchronized
    fun clear() {
        pending.value = null
    }
}
