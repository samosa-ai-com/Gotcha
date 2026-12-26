package com.gotcha.agent

import com.gotcha.data.RunSummary

/**
 * An [AgentEvents] that records what the agent loop emitted instead of driving a UI,
 * so tests can assert on the loop's externally visible behaviour.
 */
class RecordingAgentEvents : AgentEvents {

    val uiMessages = mutableListOf<String>()
    val activities = mutableListOf<String?>()
    val assistantReplies = mutableListOf<String>()
    val permissionRequests = mutableListOf<String>()
    val confirmationRequests = mutableListOf<String>()
    val runSummaries = mutableListOf<RunSummary>()
    val screenCaptureChrome = mutableListOf<Boolean>()
    var screenReadDoneCount = 0
        private set
    var historyResets = 0
        private set

    /** Runtime permissions the loop asked for, in order, via [awaitPermissionGrant]. */
    val permissionAsks = mutableListOf<String>()

    /** Every foreground-control ask the loop raised (issue #98), in order. */
    val foregroundControlRequests = mutableListOf<ForegroundControlRequest>()

    /** What [awaitForegroundControl] should answer. Defaults to allowing. */
    var foregroundControlAnswer: Boolean = true

    /** [onForegroundControlChanged] calls, as (active, app label). */
    val foregroundControlChanges = mutableListOf<Pair<Boolean, String?>>()

    /** What [awaitConfirmation] should answer. Defaults to approving. */
    var confirmationAnswer: Boolean = true

    /**
     * What [awaitPermissionGrant] should answer. Takes the permission so a test
     * can actually grant it before saying yes — a retry that finds it still
     * missing proves nothing.
     */
    var permissionAnswer: (String) -> Boolean = { false }

    /** What [awaitQuestionAnswer] should answer. */
    var questionAnswer: String = ""

    override fun onUi(
        kind: MessageKind,
        text: String,
        imageBase64: String?,
        subAgentSteps: List<String>,
        reasoningContent: String?
    ) {
        uiMessages += text
    }

    override fun onActivity(activity: String?) {
        activities += activity
    }

    override fun onTokenCount(totalTokens: Int) = Unit

    override fun onAssistantReply(text: String) {
        assistantReplies += text
    }

    override fun onSubAgentUpdate(running: String?, currentAction: String?) = Unit

    override fun onPermissionRequest(marker: String) {
        permissionRequests += marker
    }

    override suspend fun awaitPermissionGrant(permission: String): Boolean {
        permissionAsks += permission
        return permissionAnswer(permission)
    }

    /**
     * What [awaitSpecialAccessGrant] should answer.
     *
     * Counted, so a test can prove the loop actually blocked on it: the bug this
     * replaced answered instantly, and only an assertion on the ask shows that.
     */
    var specialAccessAnswer: (String) -> Boolean = { false }
    var specialAccessWait: (suspend (String) -> Boolean)? = null
    val specialAccessAsks = mutableListOf<String>()

    override suspend fun awaitSpecialAccessGrant(marker: String): Boolean {
        specialAccessAsks += marker
        return specialAccessWait?.invoke(marker) ?: specialAccessAnswer(marker)
    }

    override fun isSpecialAccessGranted(marker: String): Boolean? = specialAccessAnswer(marker)

    override fun onHistoryReset() {
        historyResets++
    }

    override fun onRunSummary(runSummary: RunSummary) {
        runSummaries += runSummary
    }

    override fun onScreenCaptureChrome(hide: Boolean) {
        screenCaptureChrome += hide
    }

    override fun onScreenReadDone() {
        screenReadDoneCount++
    }

    override suspend fun awaitQuestionAnswer(question: PendingQuestion): String = questionAnswer

    override suspend fun awaitForegroundControl(request: ForegroundControlRequest): Boolean {
        foregroundControlRequests += request
        return foregroundControlAnswer
    }

    override fun onForegroundControlChanged(active: Boolean, appLabel: String?) {
        foregroundControlChanges += active to appLabel
    }

    override suspend fun awaitConfirmation(toolNames: List<String>, description: String): Boolean {
        confirmationRequests += "${toolNames.joinToString(",")}: $description"
        return confirmationAnswer
    }
}
