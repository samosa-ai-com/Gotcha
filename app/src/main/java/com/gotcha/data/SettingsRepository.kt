package com.gotcha.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import com.gotcha.BuildConfig
import com.gotcha.audio.AudioProvider
import com.gotcha.i18n.Language
import com.gotcha.ui.theme.Skins
import java.util.concurrent.atomic.AtomicBoolean

/**
 * When the wake-word listener is allowed to run, relative to the screen state.
 *
 * The listener's idle cost (issue #37, `docs/benchmark/wake-word-idle.md`) is
 * dominated by holding the microphone — the `AudioIn` wake lock, not the
 * inference. These modes trade how much of the day that happens for where the
 * user is most likely to want a hands-free trigger.
 */
/** How much of the reply a task-finished notification shows (issue #97). */
enum class CompletionPreview {
    /** Only the chat title and whether the task finished, failed or stopped. */
    NONE,

    /** The first lines of the reply. */
    SHORT,

    /** The whole reply, readable by expanding the notification. */
    FULL
}

enum class WakeWordListeningMode {
    /** Listen regardless of screen state — the original always-on behaviour. */
    ALWAYS,

    /** Listen only while the screen is on, so the mic LED is off when it is not. */
    SCREEN_ON,

    /** Listen only while the screen is off, for hands-free use away from the app. */
    SCREEN_OFF;

    /** Whether the listener should run given the current screen interactivity. */
    fun allows(screenInteractive: Boolean): Boolean = when (this) {
        ALWAYS -> true
        SCREEN_ON -> screenInteractive
        SCREEN_OFF -> !screenInteractive
    }
}

/**
 * Chat context budget, in tokens, for a fresh install.
 */
const val DEFAULT_MAX_CONTEXT_TOKENS = 256_000

/**
 * How long a model request may go without the server sending anything, in
 * seconds, for a fresh install. Requests are not streamed, so this has to cover
 * the model writing its whole reply (#104). 0 means never time out.
 */
const val DEFAULT_API_TIMEOUT_SECONDS = 180L

/** Daily tip time for a fresh install: 10:00, in minutes after midnight. */
const val DEFAULT_DAILY_TIP_MINUTE = 10 * 60

/** Days without opening Gotcha before the inactivity reminder, as the issue (#100) suggests. */
const val DEFAULT_INACTIVITY_DAYS = 4

/** Quiet hours for a fresh install: 22:00 to 08:00. */
const val DEFAULT_QUIET_START_MINUTE = 22 * 60
const val DEFAULT_QUIET_END_MINUTE = 8 * 60

/** The currencies Personal Info offers, and `update_gotcha_settings` accepts. */
val SUPPORTED_CURRENCIES: List<String> = listOf("USD", "EUR", "GBP", "INR", "CAD", "AUD", "JPY", "CNY", "RUB")

/**
 * The connector auto-sync intervals offered, in minutes, with the label shown
 * for each. 1m is the floor: the loop driving auto-sync ticks every 60s, so
 * anything finer would be a setting the app cannot honour.
 */
val CONNECTOR_AUTO_REFRESH_STEPS: List<Pair<Int, String>> = listOf(
    0 to "Off",
    1 to "1m",
    2 to "2m",
    5 to "5m",
    10 to "10m",
    15 to "15m",
    30 to "30m",
    120 to "2h"
)

/** Proactive notifications a day: room for the tip and one reminder. */
const val DEFAULT_MAX_LOCAL_NOTIFICATIONS_PER_DAY = 2

/**
 * The budget before [DEFAULT_MAX_CONTEXT_TOKENS] was raised. A stored copy of
 * exactly this value is lifted once by [SettingsRepository.resolvedMaxContextTokens];
 * see the note there for why raising the default alone was not enough.
 */
private const val LEGACY_MAX_CONTEXT_TOKENS = 70_000

/** What the one-shot context-budget lift decided: the value to use, and whether to store it. */
internal data class MaxContextTokensLift(val value: Int, val writeBack: Boolean)

/**
 * Decides whether a stored context budget should be lifted to the current default.
 *
 * Only a stored value equal to the old default is lifted, and only while
 * [alreadyLifted] is false, so a user who deliberately picks 70k afterwards
 * keeps it. Kept pure and separate from the prefs read because
 * `EncryptedSharedPreferences` cannot be built under Robolectric, which would
 * otherwise leave a silent one-shot migration with no test at all.
 */
internal fun liftMaxContextTokens(stored: Int, alreadyLifted: Boolean): MaxContextTokensLift = when {
    alreadyLifted -> MaxContextTokensLift(stored, writeBack = false)
    stored == LEGACY_MAX_CONTEXT_TOKENS -> MaxContextTokensLift(DEFAULT_MAX_CONTEXT_TOKENS, writeBack = true)
    else -> MaxContextTokensLift(stored, writeBack = false)
}

/** What the one-shot API-timeout lift decided: the value to use, and whether to store it. */
internal data class ApiTimeoutLift(val value: Long, val writeBack: Boolean)

/**
 * Decides whether a stored API timeout should be lifted to [DEFAULT_API_TIMEOUT_SECONDS].
 *
 * 0 ("never time out") was the old default, so a stored 0 cannot be told apart
 * from never having chosen; it is lifted once, while [alreadyLifted] is false.
 * Any other value was typed in and is kept, and so is a 0 set after the lift.
 * Pure for the same reason as [liftMaxContextTokens].
 */
internal fun liftApiTimeout(stored: Long, alreadyLifted: Boolean): ApiTimeoutLift = when {
    alreadyLifted -> ApiTimeoutLift(stored, writeBack = false)
    stored == 0L -> ApiTimeoutLift(DEFAULT_API_TIMEOUT_SECONDS, writeBack = true)
    else -> ApiTimeoutLift(stored, writeBack = false)
}

data class Settings(
    // Which LLM backend is active. Defaults to the Samosa AI flow.
    val provider: LlmProvider = LlmProvider.SAMOSA_AI,
    val apiKey: String = "",
    val baseUrl: String = DEFAULT_BASE_URL,
    val model: String = DEFAULT_MODEL,
    // Samosa AI: backend session JWT + connected Google account (never
    // stores the Google ID token). Only used when provider == SAMOSA_AI.
    val samosaSessionToken: String = "",
    val samosaEmail: String = "",
    /** The signed-in user's name, cached from the last profile read so the drawer can show it offline. */
    val samosaDisplayName: String = "",
    val subAgentModel: String = "", // empty = same as main agent
    /**
     * Gateway model the `generate_image` tool calls, chosen in AI config.
     * Empty means [DEFAULT_IMAGE_MODEL]. Stored as the real model id (e.g.
     * `samosa-image`) so the label cannot drift from what is callable.
     */
    val imageModel: String = "",
    val navigatorModel: String = "", // empty = same as main model
    val maxToolRounds: Int = 300,
    val maxRepeatedToolCalls: Int = 20,
    val maxNavigationToolCalls: Int = 30,
    val saveNavigationDebugFrames: Boolean = false,
    /**
     * How many consecutive rounds may consist only of delegation tools
     * (`task`, `navigate_app`) before the run is stopped. A sub-agent hands
     * back a text report and nothing else, so a round that only delegates
     * shows the model no new evidence — repeating it is the re-delegation
     * loop from issue #20, which the byte-identical guard cannot see because
     * each call carries a freshly rephrased task string.
     */
    val maxConsecutiveDelegations: Int = 3,
    val maxContextTokens: Int = DEFAULT_MAX_CONTEXT_TOKENS,
    val apiTimeoutSeconds: Long = DEFAULT_API_TIMEOUT_SECONDS,
    // TTS / STT settings
    val ttsProvider: AudioProvider = AudioProvider.ANDROID,
    val ttsApiBaseUrl: String = "",
    val ttsApiKey: String = "",
    val ttsApiModel: String = "",
    val ttsVoice: String = "",
    // Voices for the two hosts of synthesize_podcast_dialogue. Blank falls back
    // to [ttsVoice] for host A and to a deterministically different voice from
    // the model's own list for host B, so the hosts stay distinguishable.
    val podcastHostAVoice: String = "",
    val podcastHostBVoice: String = "",
    val sttProvider: AudioProvider = AudioProvider.ANDROID,
    val sttApiBaseUrl: String = "",
    val sttApiKey: String = "",
    val sttApiModel: String = "",
    val sttLanguage: String = "",
    /**
     * Android Built-in's text-to-speech engine, by package (`com.google.android.tts`);
     * blank follows the phone's preferred engine. An engine that's been
     * uninstalled falls back to the phone's, as Android does.
     */
    val androidTtsEngine: String = "",
    /** A voice of [androidTtsEngine] by name; blank, or a voice in another language, uses the engine's own. */
    val androidTtsVoice: String = "",
    /** Android Built-in's speech recognizer, as a flattened component; blank follows the phone's. */
    val androidSttService: String = "",
    /**
     * Recognise speech on the phone only (Android 12+). When the phone can't,
     * voice input fails with a message rather than using a network recognizer.
     */
    val androidSttOnDeviceOnly: Boolean = false,
    val autoReadReplies: Boolean = false,
    /**
     * Speak the reply to a message sent by voice even when [autoReadReplies] is
     * off. On by default; off for people who dictate where the reply shouldn't
     * be heard.
     */
    val autoReadVoiceReplies: Boolean = true,
    /**
     * Buzz when a reply arrives. On by default: a reply can land while the user
     * is in another app, and the pattern is distinct from the error buzz so it
     * says *how* the turn ended, not just that it did.
     */
    val notifyVibrationEnabled: Boolean = true,
    /** Chime when a reply arrives. Off by default — audible in a way a buzz is not. */
    val notifyChimeEnabled: Boolean = false,
    /**
     * Post a system notification when a chat run ends while Gotcha is in the
     * background (issue #97). On by default: without it a finished task is only
     * a buzz the user may not feel.
     */
    val chatCompletionNotificationsEnabled: Boolean = true,
    val chatCompletionPreview: CompletionPreview = CompletionPreview.SHORT,
    /**
     * A daily notification suggesting one thing to try, which opens a new chat
     * with that prompt ready to send (issue #101). On by default; off in
     * Settings → Notifications.
     */
    val dailyTipsEnabled: Boolean = true,
    /** When the daily tip arrives, as minutes after local midnight. */
    val dailyTipMinuteOfDay: Int = DEFAULT_DAILY_TIP_MINUTE,
    /**
     * Master switch for Gotcha's own proactive notifications (issue #100):
     * reminders about unfinished chats, routines and quiet spells, and the daily
     * tip. Task-finished notifications and server messages have their own.
     */
    val localNotificationsEnabled: Boolean = true,
    /** Remind the user after [inactivityDays] without opening Gotcha. */
    val inactivityRemindersEnabled: Boolean = true,
    val inactivityDays: Int = DEFAULT_INACTIVITY_DAYS,
    /** Remind about a chat whose task failed, was stopped or ended on a question. */
    val unfinishedChatRemindersEnabled: Boolean = true,
    /** Suggest a request the user makes regularly when it is due again. */
    val routineSuggestionsEnabled: Boolean = true,
    /** No proactive notification between these times (minutes after midnight). */
    val quietHoursEnabled: Boolean = true,
    val quietHoursStartMinute: Int = DEFAULT_QUIET_START_MINUTE,
    val quietHoursEndMinute: Int = DEFAULT_QUIET_END_MINUTE,
    /** At most this many proactive notifications a day. */
    val maxLocalNotificationsPerDay: Int = DEFAULT_MAX_LOCAL_NOTIFICATIONS_PER_DAY,
    /**
     * Whether notifications may name chats and requests. Off, they stay generic.
     * Chats kept out of notifications are never named either way.
     */
    val notificationsMentionChats: Boolean = true,
    val assistiveBallEnabled: Boolean = false,
    val wakeWordEnabled: Boolean = false,
    val wakeWordSensitivity: Float = 0.75f,
    val wakeWordListeningMode: WakeWordListeningMode = WakeWordListeningMode.ALWAYS,
    /**
     * Switch Night Light off for screenshots the user takes from the ball or Screen
     * Lens, then back on (#78). Off by default: the screen visibly loses its tint
     * for a few seconds, and it only works with the secure-settings grant or root.
     */
    val pauseNightLightForScreenshots: Boolean = false,
    /** Server-driven notifications from `<SAMOSA_API_URL>/v1/gotcha/notifications`. */
    val serverMessagesEnabled: Boolean = true,
    /**
     * A notification when a newer Gotcha is published (issue #126), from a
     * background check of update.json about twice a day. On by default.
     */
    val updateNotificationsEnabled: Boolean = true,
    /** Epoch millis of the last successful server-messages fetch. 0 = never. */
    val serverMessagesLastFetchedAt: Long = 0L,
    /** Last seen ETag from the notifications endpoint; round-tripped in `If-None-Match`. */
    val serverMessagesEtag: String = "",
    // ---- Appearance (Settings ▸ Appearance) ----
    /**
     * Which skin is painted. Stored as the id string rather than an enum so a
     * build that drops a skin degrades to the default instead of throwing on a
     * value it no longer knows.
     *
     * Keep this default in sync with [com.gotcha.ui.theme.Skins.DEFAULT_ID] — a
     * fresh install that never runs the migration reads it straight from here.
     */
    val skinId: String = "vellum",
    val disabledSkills: Set<String> = emptySet(),
    /**
     * Ids of connectors the user switched off. Credentials survive (re-enabling
     * needs no re-auth), but the connector contributes no tools and its skills
     * stop being injected.
     */
    val disabledConnectors: Set<String> = emptySet(),
    /** Interval in minutes for automatic background tool/connector refresh. 0 = Disabled (Manual only). Default: 30 minutes. */
    val connectorAutoRefreshIntervalMinutes: Int = 30,
    /** Epoch millis when connectors were last auto-refreshed or sync triggered. */
    val connectorLastRefreshedAt: Long = 0L,
    // Proactive Assistance Settings
    val proactiveEnabled: Boolean = true,
    val proactiveScanScreen: Boolean = true,
    val proactiveScanClipboard: Boolean = true,
    val proactiveScanNotifications: Boolean = true,
    val proactiveOtpEnabled: Boolean = true,
    val proactiveAutoCopyOtp: Boolean = true,
    val proactiveAppBlacklist: Set<String> = emptySet(),
    // ---- Personal info (Settings ▸ About you) ----
    // Everything the user chooses to tell the agent about themselves. All of it
    // is optional, and all of it reaches the model's system prompt — see
    // AgentEngine's <user_profile> block and the style directive.
    /** What the user wants to be called. */
    val userName: String = "",
    /** Where the user is, in their own words ("Munich, Germany"). Grounds dates, units and prices. */
    val userLocation: String = "",
    /** What the user does — role, field, seniority. */
    val userOccupation: String = "",
    /** Free-text background: anything the agent should know about them by default. */
    val userBackground: String = "",
    /**
     * Free-text output preferences ("no bullet lists", "always show the command
     * you ran"). Kept apart from [userBackground] because it is an instruction
     * about *how* to answer, not a fact, and is injected next to the language
     * directive rather than into the profile block.
     */
    val userResponseStyle: String = "",
    /**
     * The language the assistant *writes* its answers in — the reply directive
     * and the `<user_profile>` fact in `AgentEngine`. Persisted as a
     * [com.gotcha.i18n.Language] label; the value must stay stable.
     */
    val preferredLanguage: String = "English",
    /**
     * The language speech is spoken and heard in, or blank to follow
     * [preferredLanguage] — see [effectiveVoiceLanguage].
     *
     * Split out from [preferredLanguage] because the two are genuinely separate
     * choices: plenty of people want answers written in English but read aloud
     * (and dictated) in their own language. Blank by default so every install
     * that predates the split keeps behaving exactly as it did.
     */
    val voiceLanguage: String = "",
    val preferredCurrency: String = "USD",
    val communitySkillHosts: Set<String> = setOf(BuildConfig.SAMOSA_SKILL_HOST),
    /**
     * Version tag of the Terms / Disclaimer / Data Retention bundle the user has
     * accepted. Empty string means "never accepted." The first-launch consent
     * dialog writes the current [LEGAL_VERSION] here when the user agrees;
     * MainActivity re-prompts whenever the stored tag is older than
     * [LEGAL_VERSION], so a meaningful change to the legal copy forces re-acceptance
     * without losing any user data.
     */
    val legalAcceptedVersion: String = "",
    // ---- Guided setup (the feature tour) ----
    /** False on a fresh install, which is what launches the tour. */
    val hasCompletedOnboarding: Boolean = false,
    /**
     * The tour step to resume on, or blank when it is not running.
     *
     * Stored rather than derived because half the tour sends the user out to
     * Android Settings to grant a permission, and a phone under memory pressure
     * is free to kill the app while they are away. Without this the tour would
     * start again from the top on their return, which is the point most people
     * would give up on it.
     */
    val tourStepId: String = "",
    /**
     * Which edition of the tour this install has seen. A later release that adds
     * a step bumps this and replays only what is new, rather than making
     * everyone sit through the parts they have already done.
     */
    val onboardingVersion: Int = 0
) {
    /** True when the active provider has everything it needs to make requests. */
    val isConfigured: Boolean
        get() = when (provider) {
            LlmProvider.SAMOSA_AI -> samosaSessionToken.isNotBlank()
            LlmProvider.OPENAI_COMPATIBLE -> baseUrl.isNotBlank()
        }

    /**
     * Whether credentials the user has actually *saved* would answer a question.
     *
     * Stricter than [isConfigured], which on the Samosa default an untouched
     * install does not yet satisfy (no session token). The feature tour needs to
     * tell "they have set this up" from "they have not started", and a step that
     * considered itself finished before the user had done anything would be
     * exactly the kind of false progress the tour exists to avoid.
     */
    val hasUsableModel: Boolean
        get() = when (provider) {
            LlmProvider.SAMOSA_AI -> samosaSessionToken.isNotBlank() && model.isNotBlank()
            LlmProvider.OPENAI_COMPATIBLE ->
                baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()
        }

    /** The image model `generate_image` actually calls: the chosen one, else the default. */
    val effectiveImageModel: String
        get() = imageModelOrDefault(imageModel)

    /** Base URL the networking stack should actually use for the active provider. */
    val effectiveBaseUrl: String
        get() = when (provider) {
            LlmProvider.SAMOSA_AI -> LlmProvider.SAMOSA_BASE_URL
            LlmProvider.OPENAI_COMPATIBLE -> baseUrl
        }

    /** Bearer token the networking stack should attach for the active provider. */
    val effectiveApiKey: String
        get() = when (provider) {
            LlmProvider.SAMOSA_AI -> samosaSessionToken
            LlmProvider.OPENAI_COMPATIBLE -> apiKey
        }

    /** Base URL the TTS engine should actually use. Samosa AI maps to the
     *  shared OpenAI-compatible proxy, but only when a session token is present
     *  — otherwise the URL is empty so the engine refuses to make calls until
     *  the user re-signs-in. user-supplied API mode uses the user's URL. */
    val effectiveTtsBaseUrl: String
        get() = when (ttsProvider) {
            AudioProvider.SAMOSA_AI ->
                if (samosaSessionToken.isNotBlank()) LlmProvider.SAMOSA_BASE_URL else ""
            AudioProvider.API -> ttsApiBaseUrl
            else -> ""
        }

    /** Base URL the STT engine should actually use. Samosa AI maps to the
     *  shared OpenAI-compatible proxy, but only when a session token is present
     *  — otherwise the URL is empty so the engine refuses to make calls until
     *  the user re-signs-in. user-supplied API mode uses the user's URL. */
    val effectiveSttBaseUrl: String
        get() = when (sttProvider) {
            AudioProvider.SAMOSA_AI ->
                if (samosaSessionToken.isNotBlank()) LlmProvider.SAMOSA_BASE_URL else ""
            AudioProvider.API -> sttApiBaseUrl
            else -> ""
        }

    /** Bearer token for TTS endpoint. Samosa AI uses the session JWT directly;
     *  External API uses the user key with fallback to the LLM's API key. */
    val effectiveTtsApiKey: String
        get() = when (ttsProvider) {
            AudioProvider.SAMOSA_AI -> samosaSessionToken
            AudioProvider.API -> ttsApiKey.ifBlank { effectiveApiKey }
            else -> ""
        }

    /** Bearer token for STT endpoint. Samosa AI uses the session JWT directly;
     *  External API uses the user key with fallback to the LLM's API key. */
    val effectiveSttApiKey: String
        get() = when (sttProvider) {
            AudioProvider.SAMOSA_AI -> samosaSessionToken
            AudioProvider.API -> sttApiKey.ifBlank { effectiveApiKey }
            else -> ""
        }

    /**
     * The language TTS speaks and STT listens in: the explicit [voiceLanguage]
     * when one is set, otherwise the reply language. [sttLanguage] still wins
     * for transcription specifically, since it is a per-model override.
     */
    val effectiveVoiceLanguage: Language
        get() = Language.fromLabel(voiceLanguage.ifBlank { preferredLanguage })

    /** True when Samosa AI is selected and a session token exists. */
    val isSamosaAuthenticated: Boolean
        get() = provider == LlmProvider.SAMOSA_AI && samosaSessionToken.isNotBlank()

    /**
     * True when both the chosen TTS and STT providers have what they need to
     * actually make a call. Samosa AI needs the session JWT; user-supplied
     * External API needs the base URL; Android and None are always ready.
     */
    val isSpeechConfigured: Boolean
        get() {
            val ttsOk = when (ttsProvider) {
                AudioProvider.SAMOSA_AI -> samosaSessionToken.isNotBlank()
                AudioProvider.API -> ttsApiBaseUrl.isNotBlank()
                else -> true
            }
            val sttOk = when (sttProvider) {
                AudioProvider.SAMOSA_AI -> samosaSessionToken.isNotBlank()
                AudioProvider.API -> sttApiBaseUrl.isNotBlank()
                else -> true
            }
            return ttsOk && sttOk
        }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1/"
        const val DEFAULT_MODEL = "chai-small"

        /**
         * Gateway model used by the `generate_image` tool.
         *
         * A virtual model, not a provider model: which backend actually renders
         * the image is a server-side routing decision the user never sees, and
         * naming a backend here would leak an operational detail into a public
         * repository. The id is the same one the server publishes in
         * `/v1/models` (categorised `image`), so the label cannot drift from
         * what is callable.
         *
         * This is the fast, everyday tier. A larger paid tier
         * (`samosa-image-medium`) is planned for Pro and is not wired yet.
         */
        const val DEFAULT_IMAGE_MODEL = "samosa-image"

        /** [model], or [DEFAULT_IMAGE_MODEL] when none is chosen; see [effectiveImageModel]. */
        fun imageModelOrDefault(model: String): String = model.ifBlank { DEFAULT_IMAGE_MODEL }
    }
}

/**
 * Which skin an install lands on when it has never chosen one.
 *
 * Appearance used to be two settings — a Deep Space theme plus a light/dark
 * mode — and is now a single skin per look. Someone who had deliberately set
 * their app light must not be handed the dark one on upgrade, which is the
 * whole reason this exists. It runs once: [SettingsRepository] writes the
 * result, and every later load reads that instead.
 *
 * A legacy light/dark choice keeps the matching Deep Space skin. SYSTEM was the
 * stored default, so it was the theme the app actually showed for most installs
 * — it stays on Deep Space Dark rather than silently flipping those users from
 * dark to light. Only an install that never wrote the field (a fresh install,
 * where the new skin system replaced `theme_mode` entirely) lands on Vellum.
 *
 * @param legacyThemeMode the old `theme_mode` value, or null if never set.
 */
internal fun migrateSkinId(legacyThemeMode: String?): String =
    when (legacyThemeMode) {
        LEGACY_THEME_MODE_LIGHT -> SKIN_DEEP_SPACE_LIGHT
        LEGACY_THEME_MODE_DARK, LEGACY_THEME_MODE_SYSTEM -> SKIN_DEEP_SPACE_DARK
        else -> SKIN_VELLUM
    }

/**
 * Maps a retired stored skin id to its replacement, or null to leave the
 * stored value alone. Pure so the mapping is testable without preferences.
 */
internal fun retiredSkinIdReplacement(stored: String?): String? =
    if (stored == "nocturne") Skins.Samosa.id else null

/** The preference file [SettingsRepository] encrypts into. */
internal const val SETTINGS_PREFS_FILE = "gotcha_settings"

/**
 * The raw preference file underneath [SettingsRepository], for change
 * notification and nothing else. Everything in it is encrypted; read values
 * through the repository.
 *
 * This exists because [EncryptedSharedPreferences] holds its listener list on
 * the *wrapper*, and `create` hands back a new wrapper every call — so a
 * listener registered through one `SettingsRepository` is never told about a
 * write made through another one, which is every write the app actually makes.
 * The file beneath is the process-wide singleton the framework caches, and it
 * notifies whoever wrote to it.
 *
 * Keys arrive encrypted, so a listener cannot match on one. Read the setting
 * back and compare instead.
 */
fun settingsChangeNotifier(context: Context): SharedPreferences =
    context.applicationContext.getSharedPreferences(SETTINGS_PREFS_FILE, Context.MODE_PRIVATE)

/**
 * A [settingsChangeNotifier] listener that runs [onChange] once per burst of
 * writes, on [handler]'s thread, instead of once per key.
 *
 * [SettingsRepository.save] rewrites every key, and each value is re-encrypted
 * under a fresh IV, so the framework sees every key as changed: one save is
 * one notification per setting, delivered synchronously inside `apply()` on
 * the saving thread. A listener that reads settings back on each of those
 * multiplies the decrypts by the number of keys, which on a slow phone is
 * seconds on the main thread — long enough for an ANR from tapping a skin.
 *
 * Posting means [onChange] runs after the burst, so it reads the finished
 * write; the pending flag keeps the burst to a single post. Hold the returned
 * listener in a field: the framework keeps listeners weakly.
 */
fun coalescedSettingsListener(
    handler: Handler = Handler(Looper.getMainLooper()),
    onChange: () -> Unit
): SharedPreferences.OnSharedPreferenceChangeListener {
    val pending = AtomicBoolean(false)
    return SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        if (pending.compareAndSet(false, true)) {
            handler.post {
                pending.set(false)
                onChange()
            }
        }
    }
}

internal const val SKIN_DEEP_SPACE_DARK = "deepspace"
internal const val SKIN_DEEP_SPACE_LIGHT = "deepspace_light"
internal const val SKIN_VELLUM = "vellum"
private const val LEGACY_THEME_MODE_LIGHT = "LIGHT"
private const val LEGACY_THEME_MODE_DARK = "DARK"
private const val LEGACY_THEME_MODE_SYSTEM = "SYSTEM"

interface SettingsStore {
    fun load(): Settings
    fun save(settings: Settings)

    /**
     * Write just the auto-refresh interval.
     *
     * [save] rewrites all 58 keys, so the usual load-copy-save clobbers any
     * field another writer changed in between. The connector screen sets this
     * from a slider while [saveConnectorLastRefreshedAt] is being written by a
     * refresh on another thread, and whichever load ran first used to win.
     *
     * The default keeps that old read-modify-write, which is fine for stores
     * with no concurrency; [SettingsRepository] narrows it to one key.
     */
    fun saveConnectorAutoRefreshIntervalMinutes(minutes: Int) {
        save(load().copy(connectorAutoRefreshIntervalMinutes = minutes))
    }

    /** Write just the last-refreshed stamp. See [saveConnectorAutoRefreshIntervalMinutes]. */
    fun saveConnectorLastRefreshedAt(millis: Long) {
        save(load().copy(connectorLastRefreshedAt = millis))
    }
}

/** Stores credentials in EncryptedSharedPreferences (PRD R6). Never logged. */
@Suppress("TooManyFunctions")
class SettingsRepository(context: Context) : SettingsStore {

    private val appContext: Context = context.applicationContext ?: context

    val prefs: SharedPreferences by lazy {
        SafeEncryptedSharedPreferences.create(context, SETTINGS_PREFS_FILE)
    }

    private fun stringSet(key: String, default: Set<String> = emptySet()): Set<String> =
        prefs.getStringSet(key, default) ?: default

    /**
     * `getString` is nullable even with a non-null default, so every field would
     * otherwise carry its own elvis — enough of them to tip [load] over detekt's
     * complexity ceiling on its own.
     */
    private fun string(key: String, default: String = ""): String =
        prefs.getString(key, default) ?: default

    /**
     * Just the skin, for the listeners that repaint on a change: one decrypt
     * where [load] does one per setting.
     */
    fun loadSkinId(): String = resolvedSkinId()

    /** Reads the stored skin, running the one-shot migration if it has not run. */
    private fun resolvedSkinId(): String {
        val stored = prefs.getString(KEY_SKIN_ID, null)
        // The retired faceted theme persists here as "nocturne" until it is
        // rewritten. Migrate it on first read so every reader of the setting,
        // not just the theme resolver, sees the replacement id.
        retiredSkinIdReplacement(stored)?.let { replacement ->
            prefs.edit().putString(KEY_SKIN_ID, replacement).apply()
            return replacement
        }
        if (stored != null) return stored
        val migrated = migrateSkinId(prefs.getString(KEY_LEGACY_THEME_MODE, null))
        prefs.edit().putString(KEY_SKIN_ID, migrated).apply()
        return migrated
    }

    /**
     * Reads the context budget, lifting a stored 70k to the current default once.
     *
     * Raising the default in [Settings] only reaches installs that never wrote
     * the key, and an APK update -- from Android Studio or a GitHub release --
     * keeps the app's data directory, so every existing user kept 70k. Anyone
     * who has opened AI Config and pressed Save has the old default written out
     * explicitly, which is indistinguishable from having chosen it.
     *
     * So this runs exactly once, tracked by its own flag rather than by the
     * value: after it has run, a user is free to set 70k back and keep it.
     */
    private fun resolvedMaxContextTokens(): Int {
        val alreadyLifted = prefs.getBoolean(KEY_MAX_CONTEXT_TOKENS_RAISED, false)
        val lift = liftMaxContextTokens(
            stored = prefs.getInt(KEY_MAX_CONTEXT_TOKENS, DEFAULT_MAX_CONTEXT_TOKENS),
            alreadyLifted = alreadyLifted
        )
        if (!alreadyLifted) {
            prefs.edit().apply {
                putBoolean(KEY_MAX_CONTEXT_TOKENS_RAISED, true)
                if (lift.writeBack) putInt(KEY_MAX_CONTEXT_TOKENS, lift.value)
            }.apply()
        }
        return lift.value
    }

    /**
     * The stored API timeout, with 0 lifted to [DEFAULT_API_TIMEOUT_SECONDS] the
     * first time this build loads settings (#104). 0 used to be the default, and
     * with it a model server that never replied left the chat on "Thinking…"
     * forever. Like [resolvedMaxContextTokens], it runs once, tracked by its own
     * flag, so a user can set 0 again afterwards and keep it.
     */
    private fun resolvedApiTimeoutSeconds(): Long {
        val alreadyLifted = prefs.getBoolean(KEY_API_TIMEOUT_LIFTED, false)
        val lift = liftApiTimeout(
            stored = prefs.getLong(KEY_API_TIMEOUT, DEFAULT_API_TIMEOUT_SECONDS),
            alreadyLifted = alreadyLifted
        )
        if (!alreadyLifted) {
            prefs.edit().apply {
                putBoolean(KEY_API_TIMEOUT_LIFTED, true)
                if (lift.writeBack) putLong(KEY_API_TIMEOUT, lift.value)
            }.apply()
        }
        return lift.value
    }

    override fun load(): Settings = Settings(
        provider = LlmProvider.fromName(prefs.getString(KEY_PROVIDER, null)),
        apiKey = string(KEY_API_KEY),
        baseUrl = string(KEY_BASE_URL, Settings.DEFAULT_BASE_URL),
        model = string(KEY_MODEL, Settings.DEFAULT_MODEL),
        samosaSessionToken = string(KEY_SAMOSA_TOKEN),
        samosaEmail = string(KEY_SAMOSA_EMAIL),
        samosaDisplayName = string(KEY_SAMOSA_DISPLAY_NAME),
        subAgentModel = string(KEY_SUB_AGENT_MODEL),
        imageModel = string(KEY_IMAGE_MODEL),
        navigatorModel = string(KEY_NAVIGATOR_MODEL),
        maxToolRounds = prefs.getInt(KEY_MAX_TOOL_ROUNDS, 300),
        maxRepeatedToolCalls = prefs.getInt(KEY_MAX_REPEATED_TOOL_CALLS, 20),
        maxNavigationToolCalls = prefs.getInt(KEY_MAX_NAVIGATION_TOOL_CALLS, 30),
        saveNavigationDebugFrames = prefs.getBoolean(KEY_SAVE_NAVIGATION_DEBUG_FRAMES, false),
        maxConsecutiveDelegations = prefs.getInt(KEY_MAX_CONSECUTIVE_DELEGATIONS, 3),
        maxContextTokens = resolvedMaxContextTokens(),
        apiTimeoutSeconds = resolvedApiTimeoutSeconds(),
        ttsProvider = runCatching {
            AudioProvider.valueOf(string(KEY_TTS_PROVIDER, "ANDROID"))
        }.getOrDefault(AudioProvider.ANDROID),
        ttsApiBaseUrl = string(KEY_TTS_API_URL),
        ttsApiKey = string(KEY_TTS_API_KEY),
        ttsApiModel = string(KEY_TTS_API_MODEL),
        ttsVoice = string(KEY_TTS_VOICE),
        podcastHostAVoice = string(KEY_PODCAST_HOST_A_VOICE),
        podcastHostBVoice = string(KEY_PODCAST_HOST_B_VOICE),
        sttProvider = runCatching {
            AudioProvider.valueOf(string(KEY_STT_PROVIDER, "ANDROID"))
        }.getOrDefault(AudioProvider.ANDROID),
        sttApiBaseUrl = string(KEY_STT_API_URL),
        sttApiKey = string(KEY_STT_API_KEY),
        sttApiModel = string(KEY_STT_API_MODEL),
        sttLanguage = string(KEY_STT_LANGUAGE),
        androidTtsEngine = string(KEY_ANDROID_TTS_ENGINE),
        androidTtsVoice = string(KEY_ANDROID_TTS_VOICE),
        androidSttService = string(KEY_ANDROID_STT_SERVICE),
        androidSttOnDeviceOnly = prefs.getBoolean(KEY_ANDROID_STT_ON_DEVICE_ONLY, false),
        autoReadReplies = prefs.getBoolean(KEY_AUTO_READ, false),
        autoReadVoiceReplies = prefs.getBoolean(KEY_AUTO_READ_VOICE, true),
        notifyVibrationEnabled = prefs.getBoolean(KEY_NOTIFY_VIBRATION, true),
        notifyChimeEnabled = prefs.getBoolean(KEY_NOTIFY_CHIME, false),
        chatCompletionNotificationsEnabled = prefs.getBoolean(KEY_CHAT_COMPLETION_NOTIFICATIONS, true),
        chatCompletionPreview = runCatching {
            CompletionPreview.valueOf(string(KEY_CHAT_COMPLETION_PREVIEW, "SHORT"))
        }.getOrDefault(CompletionPreview.SHORT),
        dailyTipsEnabled = prefs.getBoolean(KEY_DAILY_TIPS, true),
        dailyTipMinuteOfDay = prefs.getInt(KEY_DAILY_TIP_MINUTE, DEFAULT_DAILY_TIP_MINUTE),
        localNotificationsEnabled = prefs.getBoolean(KEY_LOCAL_NOTIFICATIONS, true),
        inactivityRemindersEnabled = prefs.getBoolean(KEY_INACTIVITY_REMINDERS, true),
        inactivityDays = prefs.getInt(KEY_INACTIVITY_DAYS, DEFAULT_INACTIVITY_DAYS),
        unfinishedChatRemindersEnabled = prefs.getBoolean(KEY_UNFINISHED_REMINDERS, true),
        routineSuggestionsEnabled = prefs.getBoolean(KEY_ROUTINE_SUGGESTIONS, true),
        quietHoursEnabled = prefs.getBoolean(KEY_QUIET_HOURS, true),
        quietHoursStartMinute = prefs.getInt(KEY_QUIET_START, DEFAULT_QUIET_START_MINUTE),
        quietHoursEndMinute = prefs.getInt(KEY_QUIET_END, DEFAULT_QUIET_END_MINUTE),
        maxLocalNotificationsPerDay = prefs.getInt(KEY_MAX_LOCAL_PER_DAY, DEFAULT_MAX_LOCAL_NOTIFICATIONS_PER_DAY),
        notificationsMentionChats = prefs.getBoolean(KEY_MENTION_CHATS, true),
        assistiveBallEnabled = prefs.getBoolean(KEY_ASSISTIVE_BALL, false),
        wakeWordEnabled = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false),
        wakeWordSensitivity = prefs.getFloat(KEY_WAKE_WORD_SENSITIVITY, 0.75f),
        wakeWordListeningMode = runCatching {
            WakeWordListeningMode.valueOf(string(KEY_WAKE_WORD_LISTENING_MODE, "ALWAYS"))
        }.getOrDefault(WakeWordListeningMode.ALWAYS),
        pauseNightLightForScreenshots = prefs.getBoolean(KEY_PAUSE_NIGHT_LIGHT, false),
        serverMessagesEnabled = prefs.getBoolean(KEY_SERVER_MESSAGES_ENABLED, true),
        updateNotificationsEnabled = prefs.getBoolean(KEY_UPDATE_NOTIFICATIONS_ENABLED, true),
        serverMessagesLastFetchedAt = prefs.getLong(KEY_SERVER_MESSAGES_LAST_FETCHED, 0L),
        serverMessagesEtag = string(KEY_SERVER_MESSAGES_ETAG),
        skinId = resolvedSkinId(),
        disabledSkills = stringSet(KEY_DISABLED_SKILLS),
        disabledConnectors = stringSet(KEY_DISABLED_CONNECTORS),
        connectorAutoRefreshIntervalMinutes = prefs.getInt(KEY_CONNECTOR_AUTO_REFRESH_INTERVAL, 30),
        connectorLastRefreshedAt = prefs.getLong(KEY_CONNECTOR_LAST_REFRESHED, 0L),
        proactiveEnabled = prefs.getBoolean(KEY_PROACTIVE_ENABLED, true),
        proactiveScanScreen = prefs.getBoolean(KEY_PROACTIVE_SCAN_SCREEN, true),
        proactiveScanClipboard = prefs.getBoolean(KEY_PROACTIVE_SCAN_CLIPBOARD, true),
        proactiveScanNotifications = prefs.getBoolean(KEY_PROACTIVE_SCAN_NOTIFICATIONS, true),
        proactiveOtpEnabled = prefs.getBoolean(KEY_PROACTIVE_OTP_ENABLED, true),
        proactiveAutoCopyOtp = prefs.getBoolean(KEY_PROACTIVE_AUTO_COPY_OTP, true),
        proactiveAppBlacklist = stringSet(KEY_PROACTIVE_BLACKLIST),
        userName = string(KEY_USER_NAME),
        userLocation = string(KEY_USER_LOCATION),
        userOccupation = string(KEY_USER_OCCUPATION),
        userBackground = string(KEY_USER_BACKGROUND),
        userResponseStyle = string(KEY_USER_RESPONSE_STYLE),
        preferredLanguage = string(KEY_PREFERRED_LANGUAGE, "English"),
        voiceLanguage = string(KEY_VOICE_LANGUAGE),
        preferredCurrency = string(KEY_PREFERRED_CURRENCY, "USD"),
        communitySkillHosts = stringSet(KEY_COMMUNITY_SKILL_HOSTS, defaultCommunitySkillHosts),
        legalAcceptedVersion = string(KEY_LEGAL_ACCEPTED_VERSION),
        hasCompletedOnboarding = prefs.getBoolean(KEY_ONBOARDING_DONE, false),
        tourStepId = string(KEY_TOUR_STEP),
        onboardingVersion = prefs.getInt(KEY_ONBOARDING_VERSION, 0)
    )

    override fun saveConnectorAutoRefreshIntervalMinutes(minutes: Int) {
        prefs.edit().putInt(KEY_CONNECTOR_AUTO_REFRESH_INTERVAL, minutes).apply()
    }

    override fun saveConnectorLastRefreshedAt(millis: Long) {
        prefs.edit().putLong(KEY_CONNECTOR_LAST_REFRESHED, millis).apply()
    }

    override fun save(settings: Settings) {
        prefs.edit()
            .putString(KEY_PROVIDER, settings.provider.name)
            .putString(KEY_API_KEY, settings.apiKey)
            .putString(KEY_BASE_URL, settings.baseUrl)
            .putString(KEY_MODEL, settings.model)
            .putString(KEY_SUB_AGENT_MODEL, settings.subAgentModel)
            .putString(KEY_IMAGE_MODEL, settings.imageModel)
            .putString(KEY_NAVIGATOR_MODEL, settings.navigatorModel)
            .putInt(KEY_MAX_TOOL_ROUNDS, settings.maxToolRounds)
            .putInt(KEY_MAX_REPEATED_TOOL_CALLS, settings.maxRepeatedToolCalls)
            .putInt(KEY_MAX_NAVIGATION_TOOL_CALLS, settings.maxNavigationToolCalls)
            .putBoolean(KEY_SAVE_NAVIGATION_DEBUG_FRAMES, settings.saveNavigationDebugFrames)
            .putInt(KEY_MAX_CONSECUTIVE_DELEGATIONS, settings.maxConsecutiveDelegations)
            .putInt(KEY_MAX_CONTEXT_TOKENS, settings.maxContextTokens)
            .putLong(KEY_API_TIMEOUT, settings.apiTimeoutSeconds)
            .putString(KEY_TTS_PROVIDER, settings.ttsProvider.name)
            .putString(KEY_TTS_API_URL, settings.ttsApiBaseUrl)
            .putString(KEY_TTS_API_KEY, settings.ttsApiKey)
            .putString(KEY_TTS_API_MODEL, settings.ttsApiModel)
            .putString(KEY_TTS_VOICE, settings.ttsVoice)
            .putString(KEY_PODCAST_HOST_A_VOICE, settings.podcastHostAVoice)
            .putString(KEY_PODCAST_HOST_B_VOICE, settings.podcastHostBVoice)
            .putString(KEY_STT_PROVIDER, settings.sttProvider.name)
            .putString(KEY_STT_API_URL, settings.sttApiBaseUrl)
            .putString(KEY_STT_API_KEY, settings.sttApiKey)
            .putString(KEY_STT_API_MODEL, settings.sttApiModel)
            .putString(KEY_STT_LANGUAGE, settings.sttLanguage)
            .putString(KEY_ANDROID_TTS_ENGINE, settings.androidTtsEngine)
            .putString(KEY_ANDROID_TTS_VOICE, settings.androidTtsVoice)
            .putString(KEY_ANDROID_STT_SERVICE, settings.androidSttService)
            .putBoolean(KEY_ANDROID_STT_ON_DEVICE_ONLY, settings.androidSttOnDeviceOnly)
            .putBoolean(KEY_AUTO_READ, settings.autoReadReplies)
            .putBoolean(KEY_AUTO_READ_VOICE, settings.autoReadVoiceReplies)
            .putBoolean(KEY_NOTIFY_VIBRATION, settings.notifyVibrationEnabled)
            .putBoolean(KEY_NOTIFY_CHIME, settings.notifyChimeEnabled)
            .putBoolean(KEY_CHAT_COMPLETION_NOTIFICATIONS, settings.chatCompletionNotificationsEnabled)
            .putString(KEY_CHAT_COMPLETION_PREVIEW, settings.chatCompletionPreview.name)
            .putBoolean(KEY_DAILY_TIPS, settings.dailyTipsEnabled)
            .putInt(KEY_DAILY_TIP_MINUTE, settings.dailyTipMinuteOfDay)
            .putBoolean(KEY_LOCAL_NOTIFICATIONS, settings.localNotificationsEnabled)
            .putBoolean(KEY_INACTIVITY_REMINDERS, settings.inactivityRemindersEnabled)
            .putInt(KEY_INACTIVITY_DAYS, settings.inactivityDays)
            .putBoolean(KEY_UNFINISHED_REMINDERS, settings.unfinishedChatRemindersEnabled)
            .putBoolean(KEY_ROUTINE_SUGGESTIONS, settings.routineSuggestionsEnabled)
            .putBoolean(KEY_QUIET_HOURS, settings.quietHoursEnabled)
            .putInt(KEY_QUIET_START, settings.quietHoursStartMinute)
            .putInt(KEY_QUIET_END, settings.quietHoursEndMinute)
            .putInt(KEY_MAX_LOCAL_PER_DAY, settings.maxLocalNotificationsPerDay)
            .putBoolean(KEY_MENTION_CHATS, settings.notificationsMentionChats)
            .putBoolean(KEY_ASSISTIVE_BALL, settings.assistiveBallEnabled)
            .putBoolean(KEY_WAKE_WORD_ENABLED, settings.wakeWordEnabled)
            .putFloat(KEY_WAKE_WORD_SENSITIVITY, settings.wakeWordSensitivity)
            .putString(KEY_WAKE_WORD_LISTENING_MODE, settings.wakeWordListeningMode.name)
            .putBoolean(KEY_PAUSE_NIGHT_LIGHT, settings.pauseNightLightForScreenshots)
            .putBoolean(KEY_SERVER_MESSAGES_ENABLED, settings.serverMessagesEnabled)
            .putBoolean(KEY_UPDATE_NOTIFICATIONS_ENABLED, settings.updateNotificationsEnabled)
            .putLong(KEY_SERVER_MESSAGES_LAST_FETCHED, settings.serverMessagesLastFetchedAt)
            .putString(KEY_SERVER_MESSAGES_ETAG, settings.serverMessagesEtag)
            .putString(KEY_SKIN_ID, settings.skinId)
            .putStringSet(KEY_DISABLED_SKILLS, settings.disabledSkills)
            .putStringSet(KEY_DISABLED_CONNECTORS, settings.disabledConnectors)
            .putInt(KEY_CONNECTOR_AUTO_REFRESH_INTERVAL, settings.connectorAutoRefreshIntervalMinutes)
            .putLong(KEY_CONNECTOR_LAST_REFRESHED, settings.connectorLastRefreshedAt)
            .putBoolean(KEY_PROACTIVE_ENABLED, settings.proactiveEnabled)
            .putBoolean(KEY_PROACTIVE_SCAN_SCREEN, settings.proactiveScanScreen)
            .putBoolean(KEY_PROACTIVE_SCAN_CLIPBOARD, settings.proactiveScanClipboard)
            .putBoolean(KEY_PROACTIVE_SCAN_NOTIFICATIONS, settings.proactiveScanNotifications)
            .putBoolean(KEY_PROACTIVE_OTP_ENABLED, settings.proactiveOtpEnabled)
            .putBoolean(KEY_PROACTIVE_AUTO_COPY_OTP, settings.proactiveAutoCopyOtp)
            .putStringSet(KEY_PROACTIVE_BLACKLIST, settings.proactiveAppBlacklist)
            .putString(KEY_USER_NAME, settings.userName)
            .putString(KEY_USER_LOCATION, settings.userLocation)
            .putString(KEY_USER_OCCUPATION, settings.userOccupation)
            .putString(KEY_USER_BACKGROUND, settings.userBackground)
            .putString(KEY_USER_RESPONSE_STYLE, settings.userResponseStyle)
            .putString(KEY_PREFERRED_LANGUAGE, settings.preferredLanguage)
            .putString(KEY_VOICE_LANGUAGE, settings.voiceLanguage)
            .putString(KEY_PREFERRED_CURRENCY, settings.preferredCurrency)
            .putStringSet(KEY_COMMUNITY_SKILL_HOSTS, settings.communitySkillHosts)
            .putString(KEY_LEGAL_ACCEPTED_VERSION, settings.legalAcceptedVersion)
            .putBoolean(KEY_ONBOARDING_DONE, settings.hasCompletedOnboarding)
            .putString(KEY_TOUR_STEP, settings.tourStepId)
            .putInt(KEY_ONBOARDING_VERSION, settings.onboardingVersion)
            .apply()
    }

    /**
     * Persist tour progress alone.
     *
     * The tour moves while other screens are open and holding unsaved edits of
     * their own — that is the entire point of a coach mark. A full [save] here
     * would take the settings as they were when the page loaded and write them
     * back over whatever the user has since typed.
     */
    fun saveTourProgress(stepId: String?, completed: Boolean, version: Int) {
        prefs.edit()
            .putString(KEY_TOUR_STEP, stepId.orEmpty())
            .putBoolean(KEY_ONBOARDING_DONE, completed)
            .putInt(KEY_ONBOARDING_VERSION, version)
            .apply()
    }

    /**
     * Persist the Samosa session after a sign-in. [refreshToken] is blank when
     * the backend issues a single long-lived token.
     *
     * The session is written only here, in [rotateSamosaTokens] and in
     * [clearSamosaSession], never by [save]: screens hold a [Settings] copy
     * for minutes, and saving one must not put back a token that has since
     * been renewed, which the backend would treat as a stolen session.
     */
    fun saveSamosaSession(token: String, email: String, refreshToken: String = "") {
        prefs.edit()
            .putString(KEY_SAMOSA_TOKEN, token)
            .putString(KEY_SAMOSA_REFRESH_TOKEN, refreshToken)
            .putString(KEY_SAMOSA_EMAIL, email)
            .apply()
        // What was known about the previous session's plan does not carry over.
        com.gotcha.tools.ShellEntitlement.onSignedIn(appContext)
        com.gotcha.tools.CompanionApkSource.onSignedIn()
    }

    /** The session's tokens, read on their own: two decrypts where [load] does one per setting. */
    fun loadSamosaTokens(): com.gotcha.auth.SamosaTokens = com.gotcha.auth.SamosaTokens(
        accessToken = string(KEY_SAMOSA_TOKEN),
        refreshToken = string(KEY_SAMOSA_REFRESH_TOKEN)
    )

    /**
     * Replace both tokens after a renewal. Written with `commit`: the old
     * refresh token is already spent, so the new pair has to be on disk before
     * anything uses it, or a crash would leave a session that cannot be renewed.
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun rotateSamosaTokens(token: String, refreshToken: String) {
        prefs.edit()
            .putString(KEY_SAMOSA_TOKEN, token)
            .putString(KEY_SAMOSA_REFRESH_TOKEN, refreshToken)
            .commit()
    }

    /**
     * Remember a website sign-in that is waiting for the browser. Written with
     * `commit`: Android may stop Gotcha while the browser is open, and the
     * verifier has to be on disk to finish the sign-in when the browser returns.
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    fun savePendingSamosaSignIn(pending: com.gotcha.auth.PendingSamosaSignIn) {
        prefs.edit()
            .putString(KEY_SAMOSA_PENDING_VERIFIER, pending.verifier)
            .putString(KEY_SAMOSA_PENDING_STATE, pending.state)
            .putLong(KEY_SAMOSA_PENDING_STARTED_AT, pending.startedAtMillis)
            .commit()
    }

    /** The website sign-in waiting for the browser, or null when there is none. */
    fun loadPendingSamosaSignIn(): com.gotcha.auth.PendingSamosaSignIn? {
        val verifier = string(KEY_SAMOSA_PENDING_VERIFIER)
        val state = string(KEY_SAMOSA_PENDING_STATE)
        if (verifier.isBlank() || state.isBlank()) return null
        return com.gotcha.auth.PendingSamosaSignIn(
            verifier = verifier,
            state = state,
            startedAtMillis = prefs.getLong(KEY_SAMOSA_PENDING_STARTED_AT, 0L)
        )
    }

    fun clearPendingSamosaSignIn() {
        prefs.edit()
            .remove(KEY_SAMOSA_PENDING_VERIFIER)
            .remove(KEY_SAMOSA_PENDING_STATE)
            .remove(KEY_SAMOSA_PENDING_STARTED_AT)
            .apply()
    }

    /** Caches the signed-in user's name for the drawer; see [Settings.samosaDisplayName]. */
    fun saveSamosaDisplayName(name: String) {
        prefs.edit().putString(KEY_SAMOSA_DISPLAY_NAME, name).apply()
    }

    /** Clear the Samosa session (logout / 401). Leaves all other settings intact. */
    fun clearSamosaSession() {
        prefs.edit()
            .remove(KEY_SAMOSA_TOKEN)
            .remove(KEY_SAMOSA_REFRESH_TOKEN)
            .remove(KEY_SAMOSA_EMAIL)
            .remove(KEY_SAMOSA_DISPLAY_NAME)
            .apply()
        com.gotcha.tools.ShellEntitlement.onSignedOut(appContext)
    }

    /**
     * A per-install anonymous UUID for the feedback form, generated once and
     * persisted so repeat feedback can be cross-checked without identifying the
     * user. Independent of the Samosa account — used when not signed in.
     */
    fun anonymousFeedbackId(): String {
        val existing = prefs.getString(KEY_FEEDBACK_ANONYMOUS_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val id = java.util.UUID.randomUUID().toString()
        prefs.edit().putString(KEY_FEEDBACK_ANONYMOUS_ID, id).apply()
        return id
    }

    private companion object {
        const val KEY_PROVIDER = "llm_provider"
        const val KEY_API_KEY = "api_key"
        const val KEY_BASE_URL = "base_url"
        const val KEY_MODEL = "model"
        const val KEY_SAMOSA_TOKEN = "samosa_session_token"
        const val KEY_SAMOSA_REFRESH_TOKEN = "samosa_refresh_token"
        const val KEY_SAMOSA_PENDING_VERIFIER = "samosa_pending_sign_in_verifier"
        const val KEY_SAMOSA_PENDING_STATE = "samosa_pending_sign_in_state"
        const val KEY_SAMOSA_PENDING_STARTED_AT = "samosa_pending_sign_in_started_at"
        const val KEY_SAMOSA_EMAIL = "samosa_email"
        const val KEY_SAMOSA_DISPLAY_NAME = "samosa_display_name"
        const val KEY_SUB_AGENT_MODEL = "sub_agent_model"
        const val KEY_IMAGE_MODEL = "image_model"
        const val KEY_NAVIGATOR_MODEL = "navigator_model"
        const val KEY_MAX_TOOL_ROUNDS = "max_tool_rounds"
        const val KEY_MAX_REPEATED_TOOL_CALLS = "max_repeated_tool_calls"
        private const val KEY_SAVE_NAVIGATION_DEBUG_FRAMES = "save_navigation_debug_frames"
        const val KEY_MAX_NAVIGATION_TOOL_CALLS = "max_navigation_tool_calls"
        const val KEY_MAX_CONSECUTIVE_DELEGATIONS = "max_consecutive_delegations"
        const val KEY_MAX_CONTEXT_TOKENS = "max_context_tokens"

        /** Whether the one-shot 70k -> 256k lift has already run. */
        const val KEY_MAX_CONTEXT_TOKENS_RAISED = "max_context_tokens_raised"
        const val KEY_API_TIMEOUT = "api_timeout"

        /** Whether the one-shot 0 -> [DEFAULT_API_TIMEOUT_SECONDS] lift has already run (#104). */
        const val KEY_API_TIMEOUT_LIFTED = "api_timeout_lifted"
        const val KEY_TTS_PROVIDER = "tts_provider"
        const val KEY_TTS_API_URL = "tts_api_url"
        const val KEY_TTS_API_KEY = "tts_api_key"
        const val KEY_TTS_API_MODEL = "tts_api_model"
        const val KEY_TTS_VOICE = "tts_voice"
        const val KEY_PODCAST_HOST_A_VOICE = "podcast_host_a_voice"
        const val KEY_PODCAST_HOST_B_VOICE = "podcast_host_b_voice"
        const val KEY_STT_PROVIDER = "stt_provider"
        const val KEY_STT_API_URL = "stt_api_url"
        const val KEY_STT_API_KEY = "stt_api_key"
        const val KEY_STT_API_MODEL = "stt_api_model"
        const val KEY_STT_LANGUAGE = "stt_language"
        const val KEY_ANDROID_TTS_ENGINE = "android_tts_engine"
        const val KEY_ANDROID_TTS_VOICE = "android_tts_voice"
        const val KEY_ANDROID_STT_SERVICE = "android_stt_service"
        const val KEY_ANDROID_STT_ON_DEVICE_ONLY = "android_stt_on_device_only"
        const val KEY_AUTO_READ = "auto_read"
        const val KEY_AUTO_READ_VOICE = "auto_read_voice"
        const val KEY_NOTIFY_VIBRATION = "notify_vibration"
        const val KEY_NOTIFY_CHIME = "notify_chime"
        const val KEY_CHAT_COMPLETION_NOTIFICATIONS = "chat_completion_notifications"
        const val KEY_CHAT_COMPLETION_PREVIEW = "chat_completion_preview"
        const val KEY_DAILY_TIPS = "daily_tips_enabled"
        const val KEY_DAILY_TIP_MINUTE = "daily_tip_minute_of_day"
        const val KEY_LOCAL_NOTIFICATIONS = "local_notifications_enabled"
        const val KEY_INACTIVITY_REMINDERS = "inactivity_reminders_enabled"
        const val KEY_INACTIVITY_DAYS = "inactivity_days"
        const val KEY_UNFINISHED_REMINDERS = "unfinished_chat_reminders_enabled"
        const val KEY_ROUTINE_SUGGESTIONS = "routine_suggestions_enabled"
        const val KEY_QUIET_HOURS = "quiet_hours_enabled"
        const val KEY_QUIET_START = "quiet_hours_start_minute"
        const val KEY_QUIET_END = "quiet_hours_end_minute"
        const val KEY_MAX_LOCAL_PER_DAY = "max_local_notifications_per_day"
        const val KEY_MENTION_CHATS = "notifications_mention_chats"
        const val KEY_ASSISTIVE_BALL = "assistive_ball_enabled"
        const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"
        const val KEY_WAKE_WORD_SENSITIVITY = "wake_word_sensitivity"
        const val KEY_WAKE_WORD_LISTENING_MODE = "wake_word_listening_mode"
        const val KEY_PAUSE_NIGHT_LIGHT = "pause_night_light_for_screenshots"
        const val KEY_SERVER_MESSAGES_ENABLED = "server_messages_enabled"
        const val KEY_UPDATE_NOTIFICATIONS_ENABLED = "update_notifications_enabled"
        const val KEY_SERVER_MESSAGES_LAST_FETCHED = "server_messages_last_fetched"
        const val KEY_SERVER_MESSAGES_ETAG = "server_messages_etag"
        const val KEY_SKIN_ID = "skin_id"

        /** Only read by [migrateSkinId]; never written any more. */
        const val KEY_LEGACY_THEME_MODE = "theme_mode"
        const val KEY_DISABLED_SKILLS = "disabled_skills"
        const val KEY_DISABLED_CONNECTORS = "disabled_connectors"
        const val KEY_CONNECTOR_AUTO_REFRESH_INTERVAL = "connector_auto_refresh_interval"
        const val KEY_CONNECTOR_LAST_REFRESHED = "connector_last_refreshed"
        const val KEY_PROACTIVE_ENABLED = "proactive_enabled"
        const val KEY_PROACTIVE_SCAN_SCREEN = "proactive_scan_screen"
        const val KEY_PROACTIVE_SCAN_CLIPBOARD = "proactive_scan_clipboard"
        const val KEY_PROACTIVE_SCAN_NOTIFICATIONS = "proactive_scan_notifications"
        const val KEY_PROACTIVE_OTP_ENABLED = "proactive_otp_enabled"
        const val KEY_PROACTIVE_AUTO_COPY_OTP = "proactive_auto_copy_otp"
        const val KEY_PROACTIVE_BLACKLIST = "proactive_blacklist"
        const val KEY_USER_NAME = "user_name"
        const val KEY_USER_LOCATION = "user_location"
        const val KEY_USER_OCCUPATION = "user_occupation"
        const val KEY_USER_BACKGROUND = "user_background"
        const val KEY_USER_RESPONSE_STYLE = "user_response_style"
        const val KEY_PREFERRED_LANGUAGE = "preferred_language"
        const val KEY_VOICE_LANGUAGE = "voice_language"
        const val KEY_PREFERRED_CURRENCY = "preferred_currency"
        const val KEY_COMMUNITY_SKILL_HOSTS = "community_skill_hosts"
        const val KEY_LEGAL_ACCEPTED_VERSION = "legal_accepted_version"
        const val KEY_ONBOARDING_DONE = "onboarding_completed"
        const val KEY_TOUR_STEP = "tour_step_id"
        const val KEY_ONBOARDING_VERSION = "onboarding_version"
        const val KEY_FEEDBACK_ANONYMOUS_ID = "feedback_anonymous_id"
        val defaultCommunitySkillHosts: Set<String> = setOf(BuildConfig.SAMOSA_SKILL_HOST)
    }
}

/**
 * Bump this whenever a legal document the consent dialog shows (in
 * `assets/legal/`) changes in a way the user must re-acknowledge. The
 * first-launch consent dialog re-prompts whenever the stored accepted version is older than this
 * constant, so non-material edits (typo fixes, formatting) should leave it
 * unchanged.
 *
 * The dialog's "I am at least 18" checkbox was added without a bump, on
 * purpose: it applies to new installs only, and users who already accepted
 * version 2 are not asked again. A later bump will ask everyone for it.
 *
 * Version 3: the data retention policy gained Section 11 (optional usage
 * data) and no longer says the app has no telemetry endpoint. A material
 * change, so everyone accepts again, and with it confirms their age.
 *
 * Version 5: the Samosa AIR Terms of Service join the documents, and the
 * privacy policy now says what Samosa AIR keeps and for how long, and
 * describes the kinds of usage data the App sends.
 *
 * Not bumped on 27 December 2026, when Section 3 of the Terms became the AGPL and the
 * Samosa AIR Terms moved from the dialog to the sign-in: both only ask less of the user.
 */
const val LEGAL_VERSION: String = "5"
