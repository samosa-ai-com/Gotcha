package com.gotcha.updater

import android.content.Context

/**
 * The F-Droid build leaves the self-updater out (no downloading APKs outside
 * the store), so there is nothing to check for and no notification to post.
 * Same API as the GitHub [UpdateCheckOutcome], so [MainActivity] and
 * [com.gotcha.notifications.LocalNotificationScheduler] need no channel
 * branches: every check reports OFF.
 */
enum class UpdateCheckOutcome { OFF, CANNOT_POST, NOT_DUE, OFFLINE, QUIET_HOURS, FAILED, UP_TO_DATE, NOTIFIED }

/**
 * Always [UpdateCheckOutcome.OFF]: the F-Droid build never checks for updates.
 */
@Suppress("UnusedParameter")
internal suspend fun runUpdateCheck(
    context: Context,
    now: Long = System.currentTimeMillis()
): UpdateCheckOutcome = UpdateCheckOutcome.OFF
