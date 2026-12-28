package com.gotcha

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.util.Log
import com.gotcha.agent.ChatRunner
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Top-level application class registering process-wide uncaught exception
 * diagnostic logging.
 *
 * Each crash is logged to logcat (so `adb logcat` and the system dropbox
 * still see it) and also appended to `filesDir/crash.log` so post-mortem
 * analysis is possible from a user report even after the logcat buffer has
 * rolled over. The file is capped at the most recent [MAX_CRASH_ENTRIES]
 * entries to bound its size.
 */
class GotchaApp : Application() {

    /**
     * The chat agent and the run in progress (issue #111). Held here rather
     * than by the chat screen's ViewModel, so a run goes on after MainActivity
     * finishes; created by the first chat screen.
     */
    val chatRunner: ChatRunner by lazy { ChatRunner(this) }

    @Volatile
    private var startedActivities = 0

    /**
     * True while any of Gotcha's screens is started. False in a process an alarm
     * started with no screen at all, which a scheduled task's run needs to know
     * (issue #132): nothing else has told the runner it is out of sight.
     */
    val hasStartedActivity: Boolean get() = startedActivities > 0

    override fun onCreate() {
        super.onCreate()
        // Before anything can send a Samosa request: every client looks the session up here.
        com.gotcha.auth.SamosaSession.install(this)
        // Usage data waits for the first terms decision, and is a no-op in a build
        // without an endpoint; installed early so the crash handler below can use it.
        // The install registers right away, except in the F-Droid build, where that waits too
        // and happens only while usage data is on.
        com.gotcha.telemetry.Telemetry.install(this)
        com.gotcha.telemetry.Telemetry.ensureRegistered()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities++ == 0) com.gotcha.telemetry.Telemetry.onForeground()
                com.gotcha.telemetry.Telemetry.observeActivity(activity)
            }

            override fun onActivityStopped(activity: Activity) {
                com.gotcha.telemetry.Telemetry.stopObservingActivity(activity)
                startedActivities = (startedActivities - 1).coerceAtLeast(0)
                if (startedActivities == 0) com.gotcha.telemetry.Telemetry.onBackground()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // pdfbox ships its glyph tables as Android assets; the resource loader
        // needs a Context before the first PDF text extraction (DocumentParser).
        com.gotcha.tools.DocumentParser.init(this)
        // Persistent memory (issue #156): create Gotcha/memory/ early so it
        // exists as soon as the app opens, not only on the first agent run.
        // Best-effort: without All-files access mkdirs() fails and the agent
        // run path retries later.
        Thread {
            runCatching {
                val settings = com.gotcha.data.SettingsRepository(this).load()
                com.gotcha.data.MemoryStore.ensureDefaults(settings)
            }
            // Learn whether an installed Gotcha Shell has its Linux system, if that was never
            // asked, so the choice between it and Termux does not wait for a settings visit.
            runCatching {
                kotlinx.coroutines.runBlocking {
                    // The plan first: an account that is not Pro has no reason to wake the companion.
                    com.gotcha.tools.ShellEntitlement.refresh(this@GotchaApp)
                    com.gotcha.tools.ShellBackends.refreshIfUnknown(this@GotchaApp)
                }
            }
            // Sends what an earlier run queued, a crash included. Spaced and
            // network-gated inside, so a quick reopen does not send again.
            com.gotcha.telemetry.Telemetry.flushInBackground()
        }.start()
        setupUncaughtExceptionHandler()
    }

    private fun setupUncaughtExceptionHandler() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                Log.e(TAG, "Uncaught exception on thread ${thread.name}: ${throwable.message}", throwable)
                appendCrashLog(thread, throwable)
            } catch (_: Throwable) {
                // Ensure logging itself never throws
            }
            try {
                // Class and throwing method only, and only with usage data on.
                com.gotcha.telemetry.Telemetry.recordCrash(thread, throwable, hasStartedActivity)
            } catch (_: Throwable) {
                // Ensure logging itself never throws
            }
            // Forward to system default handler to record OS diagnostics and manage process lifecycle.
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun appendCrashLog(thread: Thread, throwable: Throwable) {
        val file = File(filesDir, CRASH_LOG_FILE)
        // SimpleDateFormat is not thread-safe; a crash loop can hit this from
        // two threads at once, so a per-call formatter is required.
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
        val stack = StringWriter().also { sw -> throwable.printStackTrace(PrintWriter(sw)) }.toString()
        val firstFrames = stack.lineSequence().take(MAX_STACK_FRAMES).joinToString("\n")
        val entry = buildString {
            append(timestamp)
            append(" | thread=").append(thread.name)
            append(" | type=").append(throwable.javaClass.name)
            append(" | message=").append(throwable.message.orEmpty())
            append('\n')
            append(firstFrames)
        }
        val existing = if (file.exists()) file.readText() else ""
        // Newest first: prepend, then trim the tail to the cap.
        file.writeText(trimToMaxEntries(entry + CRASH_ENTRY_SEPARATOR + existing))
    }

    private fun trimToMaxEntries(content: String): String {
        val entries = content.split(CRASH_ENTRY_SEPARATOR).filter { it.isNotBlank() }
        val retained = if (entries.size <= MAX_CRASH_ENTRIES) entries else entries.take(MAX_CRASH_ENTRIES)
        return retained.joinToString(CRASH_ENTRY_SEPARATOR)
    }

    companion object {
        private const val TAG = "GotchaApp"

        /** In `filesDir`. The Privacy page counts its entries (see `UsageOverview`). */
        internal const val CRASH_LOG_FILE = "crash.log"
        private const val MAX_CRASH_ENTRIES = 50
        private const val MAX_STACK_FRAMES = 20

        /**
         * Standalone block separating crash entries. Kept deliberately
         * distinctive: a Java stack frame is always `\tat ...` and exception
         * messages rarely contain a full line of equals signs, so this is safe
         * to split on where a bare `---` could collide with message text.
         */
        internal const val CRASH_ENTRY_SEPARATOR = "\n\n===== Gotcha Crash =====\n\n"
    }
}
