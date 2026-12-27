package com.gotcha

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.gotcha.agent.ChatTransferState
import com.gotcha.agent.ChatViewModel
import com.gotcha.audio.AudioApi
import com.gotcha.audio.AudioModel
import com.gotcha.audio.AudioModelDiscoveryResult
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.ModelCategory
import com.gotcha.audio.SttFailures
import com.gotcha.audio.TtsFailures
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.gotcha.auth.GoogleSignIn
import com.gotcha.auth.ReferralClipboardHelper
import com.gotcha.auth.SamosaAuthManager
import com.gotcha.auth.SamosaDashboard
import com.gotcha.auth.SamosaRedirectOutcome
import com.gotcha.auth.SamosaSignInResult
import com.gotcha.data.FeedbackChannel
import com.gotcha.data.FeedbackPrefill
import com.gotcha.data.LEGAL_VERSION
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.data.StarPromptStore
import com.gotcha.data.computeFeedbackStats
import com.gotcha.i18n.stringLookup
import com.gotcha.llm.ChatMessage
import com.gotcha.llm.LLMClient
import com.gotcha.notifications.ChatCompletionNotifier
import com.gotcha.notifications.InboxEntry
import com.gotcha.notifications.LocalNotificationScheduler
import com.gotcha.notifications.LocalNotificationStore
import com.gotcha.notifications.LocalNotifier
import com.gotcha.notifications.NotificationCategory
import com.gotcha.notifications.NotificationDispatcher
import com.gotcha.notifications.NotificationPayload
import com.gotcha.notifications.NotificationTarget
import com.gotcha.notifications.ServerMessages
import com.gotcha.scheduled.ScheduledStart
import com.gotcha.scheduled.ScheduledTaskNotifier
import com.gotcha.scheduled.ScheduledTaskRuns
import com.gotcha.scheduled.ScheduledTaskScheduler
import com.gotcha.service.AssistiveBallService
import com.gotcha.service.GotchaDeviceAdminReceiver
import com.gotcha.tools.AgentMode
import com.gotcha.tools.ScreenPerception
import com.gotcha.tools.ShellEntitlement
import com.gotcha.tools.TermuxShellBackend
import com.gotcha.tools.ToolResult
import com.gotcha.ui.AccountScreen
import com.gotcha.ui.AppDrawerContent
import com.gotcha.ui.ChatAssetsScreen
import com.gotcha.ui.ChatScreen
import com.gotcha.ui.ChatTransferDialogs
import com.gotcha.ui.ConnectorsScreen
import com.gotcha.ui.FeedbackSheet
import com.gotcha.ui.GITHUB_REPO_URL
import com.gotcha.ui.InboxScreen
import com.gotcha.ui.LocalUpsell
import com.gotcha.ui.NotificationDetailDialog
import com.gotcha.ui.PermissionAsk
import com.gotcha.ui.PermissionBlockedDialog
import com.gotcha.ui.PermissionRationaleDialog
import com.gotcha.ui.ProWelcomeDialog
import com.gotcha.ui.ReferralInviteDialog
import com.gotcha.ui.ScheduledTasksScreen
import com.gotcha.ui.SecondBrainScreen
import com.gotcha.ui.SettingsPage
import com.gotcha.ui.SettingsScreen
import com.gotcha.ui.SharePosterSheet
import com.gotcha.ui.SharePosterState
import com.gotcha.ui.SplashVideoOverlay
import com.gotcha.ui.StarPromptDialog
import com.gotcha.ui.UpsellDialog
import com.gotcha.ui.accountDisplayName
import com.gotcha.ui.rememberChatTransfer
import com.gotcha.ui.runtimePermissionAsk
import com.gotcha.ui.starPromptDueAt
import com.gotcha.ui.theme.GotchaTheme
import com.gotcha.ui.theme.SkinBackdrop
import com.gotcha.ui.theme.Skins
import com.gotcha.ui.tour.LocalTourAnchors
import com.gotcha.ui.tour.TourHost
import com.gotcha.ui.tour.TourNavigation
import com.gotcha.ui.tour.TourOverlay
import com.gotcha.ui.tour.TourPlace
import com.gotcha.ui.tour.rememberTourHost
import com.gotcha.updater.runUpdateCheck
import com.gotcha.upsell.Upsell
import com.gotcha.upsell.UpsellAudience
import com.gotcha.upsell.UpsellReason
import com.gotcha.upsell.UpsellStore
import com.gotcha.util.GotchaLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import android.provider.Settings as AndroidSettings

enum class Route { HOME, SETTINGS, CONNECTORS, ACCOUNT, INBOX, CHAT_ASSETS, SCHEDULED, SECOND_BRAIN }

/**
 * Where the user is, in the tour's vocabulary. Null means somewhere the tour has
 * nothing to say about — which is what hides the coach mark when they wander off
 * mid-step rather than pinning it over an unrelated screen.
 */
private fun tourPlaceOf(route: Route, page: SettingsPage?, drawerOpen: Boolean): TourPlace? = when {
    route == Route.HOME && drawerOpen -> TourPlace.CHAT_DRAWER
    route == Route.HOME -> TourPlace.CHAT
    route == Route.SETTINGS -> when (page) {
        null -> TourPlace.SETTINGS_HOME
        SettingsPage.AI_CONFIG -> TourPlace.AI_CONFIG
        SettingsPage.PERMISSIONS -> TourPlace.PERMISSIONS
        SettingsPage.PERSONAL_INFO -> TourPlace.PERSONAL_INFO
        else -> null
    }
    else -> null
}

/** The inverse: the route and settings page that put the user at [place]. */
private fun routeForTourPlace(place: TourPlace): Pair<Route, SettingsPage?> = when (place) {
    TourPlace.CHAT, TourPlace.CHAT_DRAWER -> Route.HOME to null
    TourPlace.SETTINGS_HOME -> Route.SETTINGS to null
    TourPlace.AI_CONFIG -> Route.SETTINGS to SettingsPage.AI_CONFIG
    TourPlace.PERMISSIONS -> Route.SETTINGS to SettingsPage.PERMISSIONS
    TourPlace.PERSONAL_INFO -> Route.SETTINGS to SettingsPage.PERSONAL_INFO
}

@Suppress("LargeClass", "TooManyFunctions")
class MainActivity : ComponentActivity() {

    private val chatViewModel: ChatViewModel by viewModels()
    private lateinit var settingsRepository: SettingsRepository
    private val starPrompt: StarPromptStore by lazy { StarPromptStore(settingsRepository.prefs) }
    private val upsellStore: UpsellStore by lazy { UpsellStore(settingsRepository.prefs) }

    /** The Samosa AI / Pro pitch on screen, with who it speaks to and why it came up. */
    private var upsellRequest by mutableStateOf<Pair<UpsellAudience, UpsellReason>?>(null)

    /** When [checkForNewProPlan] last asked the backend; 0 when not yet. */
    private var lastProPlanCheckAt = 0L

    /** Set when a return from the account website finds the plan is now Pro. */
    private var showProWelcome by mutableStateOf(false)

    /** Opens the pitch, for whichever audience this account is; Pro accounts get nothing. */
    private val openUpsell: (UpsellReason) -> Unit = { reason ->
        val audience = Upsell.audience(this, settingsRepository.load())
        if (audience != UpsellAudience.NONE) upsellRequest = audience to reason
    }
    private lateinit var samosaAuthManager: SamosaAuthManager

    /** Active notification payload for display in scrollable dialog. */
    private var notificationPayload by mutableStateOf<NotificationPayload?>(null)

    /** Set when launched from the assistive ball's "Open Chat" option. */
    private var openChatRequested by mutableStateOf(false)

    /** Chat to open, set when a task-finished notification is tapped (issue #97). */
    private var openSessionRequested by mutableStateOf<String?>(null)

    /**
     * A website sign-in that finished with no screen waiting for it (Gotcha
     * was restarted while the browser was open). The UI offers the invite-code
     * dialog for it, as it does after a sign-in from Settings.
     */
    private var samosaWelcome by mutableStateOf<SamosaSignInResult.Success?>(null)

    /** Checks, shortly after a resume, whether a website sign-in was abandoned. */
    private var samosaReturnCheck: kotlinx.coroutines.Job? = null

    /**
     * Prompt and mode a new chat should open with, set when a notification
     * offering one is tapped: a daily tip (issue #101) or a routine (#100).
     */
    private var openDraftRequested by mutableStateOf<NotificationTarget.Draft?>(null)

    /** Set when an update notification (or its inbox entry) is tapped: Settings ▸ About, checking (issue #126). */
    private var openUpdateRequested by mutableStateOf(false)
    private var openSpeechSettingsRequested by mutableStateOf(false)

    /** Gotcha's own notification history: the inbox, its unread count, per-chat privacy (issue #100). */
    private val localNotificationStore by lazy { LocalNotificationStore(applicationContext) }
    private var inboxUnread by mutableStateOf(0)

    /** Set when brought to front by the assistive ball (Operator-origin chats). */
    private var openedFromBall by mutableStateOf(false)

    /** Appearance, applied immediately when changed in Settings ▸ Appearance. */
    private var appearance by mutableStateOf(Appearance())

    // ---- "Share your Gotcha moment" poster state ----
    private val sharePoster: SharePosterState by lazy { SharePosterState(this, chatViewModel) }

    /**
     * ETag-style version of the legal bundle the user has accepted. Empty until
     * the first-launch dialog is dismissed with "I agree." Re-prompted whenever
     * [Settings.LEGAL_VERSION] (in [SettingsRepository]) is bumped.
     */
    private var legalAcceptedVersion by mutableStateOf("")

    /** The one setting that decides what the app looks like. */
    private data class Appearance(val skinId: String = Skins.DEFAULT_ID)

    /**
     * The launch video plays once per process: a warm start that reuses this
     * activity (singleTask) must not replay it. Set when playback starts, not
     * when it ends, so a rotation mid-video still lands in the app.
     */
    private object SplashGate {
        var played = false
    }

    /** Whether the launch video is still up. Field, so it survives composition. */
    private var showSplash by mutableStateOf(!SplashGate.played)

    /**
     * True once the app shell has drawn behind the launch video. Posted to the
     * decor view after setContent, so it flips after the first traversal
     * rather than during composition.
     */
    private var splashContentReady by mutableStateOf(false)

    /**
     * Repaints the window behind Compose in the current skin's ground. themes.xml
     * can only name one colour and has to guess Deep Space; once the setting has
     * been read, an activity recreate should flash the skin the user actually
     * chose rather than a slate blue they have never seen.
     */
    private fun applyLaunchBackground() {
        val skin = Skins.byId(appearance.skinId)
        window.setBackgroundDrawable(ColorDrawable(skin.launchGround.toArgb()))
    }

    private fun Settings.appearance() = Appearance(skinId = skinId)

    /**
     * Repaints when the skin is written from outside the Appearance screen — the
     * assistant's update_gotcha_settings (issue #99) — without a restart. Held in a
     * field: SharedPreferences keeps listeners weakly. Coalesced, because every
     * save notifies once per setting (see [com.gotcha.data.coalescedSettingsListener]).
     */
    private val appearanceListener = com.gotcha.data.coalescedSettingsListener { syncAppearance() }

    private fun syncAppearance() {
        val latest = Appearance(skinId = settingsRepository.loadSkinId())
        if (latest != appearance) {
            appearance = latest
            applyLaunchBackground()
        }
    }

    /** MediaProjection consent result — stores intent for screenshot capture. */
    private val mediaProjectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            GotchaLog.d("ScreenCapture") {
                "mediaProjectionLauncher: resultCode=${result.resultCode}, data=${result.data != null}"
            }
            if (result.resultCode == RESULT_OK && result.data != null) {
                ScreenPerception.mediaProjectionResultData = result.data
                Toast.makeText(this, "Screenshot permission granted.", Toast.LENGTH_SHORT).show()
                GotchaLog.d("ScreenCapture") { "mediaProjectionLauncher: consent stored successfully" }
            } else {
                android.util.Log.w("ScreenCapture", "mediaProjectionLauncher: consent denied or data null")
            }
        }

    /**
     * Health Connect uses its own permission screen rather than the standard
     * runtime dialog. The intent is built by [requestHealthConnect], which picks
     * the SDK's permission screen or a fallback that can actually be resolved
     * on the device; the grant state is re-read from the provider when the user
     * returns, because the fallback screens carry no useful result of their own.
     */
    private val healthConnectLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        lifecycleScope.launch {
            val granted = com.gotcha.tools.HealthPermissionState.refresh(this@MainActivity)
            Toast.makeText(
                this@MainActivity,
                if (granted) {
                    "Health Connect: permissions granted."
                } else {
                    "No health permissions granted."
                },
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * Termux's RUN_COMMAND permission. It is a runtime permission (Termux declares it
     * `dangerous`), but granting it is only half the journey — Termux also needs
     * `allow-external-apps=true` — so it gets its own launcher rather than the Settings row's
     * generic path, and lands the user in Termux afterwards.
     */
    private val termuxPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                openTermuxForExternalApps()
            } else {
                Toast.makeText(
                    this,
                    "Termux command permission denied — the assistant can't run Termux commands.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    /** A permission Android will no longer prompt for; the user has to re-grant it in Settings. */
    private var blockedPermissionAsk by mutableStateOf<PermissionAsk?>(null)

    /** The permission [runtimePermissionLauncher] is currently resolving. */
    private var requestedPermission: PermissionAsk? = null

    /**
     * On-demand runtime permission, requested the moment a tool needs it (issue
     * #79). The engine is waiting on the answer through
     * [ChatViewModel.onPermissionResult] and retries the tool call on a grant,
     * so every path out of here — granted, denied, permanently denied — has to
     * answer exactly once.
     */
    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val ask = requestedPermission
            requestedPermission = null
            chatViewModel.onPermissionResult(granted)
            // Two denials (or a denial in Settings) and Android stops showing the
            // dialog at all: the request returns instantly and the user is left
            // wondering why nothing happened. Say where the switch lives instead.
            if (!granted && ask != null && !shouldShowRequestPermissionRationale(ask.permission)) {
                blockedPermissionAsk = ask
            }
        }

    /**
     * The one-time notification ask raised when a request is sent (issue #97).
     * Unlike [runtimePermissionLauncher] nothing waits on it: a denial only
     * means the task-finished notification stays off.
     */
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            chatViewModel.onNotificationPermissionResult(granted)
        }

    /** Set while the microphone rationale is up, before the mic button's system prompt. */
    private var askMicPermission by mutableStateOf(false)

    /**
     * The microphone, asked for the first time the mic button is tapped (issue
     * #79). A grant starts listening straight away, so the tap that asked is the
     * tap that records; a permanent denial says where the switch lives.
     */
    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                chatViewModel.startListening()
            } else if (!shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO)) {
                blockedPermissionAsk = runtimePermissionAsk(android.Manifest.permission.RECORD_AUDIO, this@MainActivity.stringLookup())
            }
        }

    /** Set while the ball's microphone rationale is up, before its system prompt. */
    private var askBallMicPermission by mutableStateOf(false)

    /**
     * The microphone, asked when the assistive-ball toggle is flipped on
     * without a mic grant (issue #148). The ball service starts as a
     * microphone-type foreground service, which throws SecurityException —
     * killing the whole app — when RECORD_AUDIO is missing. A grant starts the
     * ball straight away and the toggle follows the service's real state via
     * the isRunning collector; a permanent denial says where the switch lives.
     */
    private val ballMicPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startForegroundService(AssistiveBallService.startIntent(this))
                persistAssistiveBall(true)
            } else if (!shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO)) {
                blockedPermissionAsk = runtimePermissionAsk(android.Manifest.permission.RECORD_AUDIO, this@MainActivity.stringLookup())
                persistAssistiveBall(false)
            } else {
                Toast.makeText(
                    this,
                    getString(R.string.ball_microphone_permission_not_granted),
                    Toast.LENGTH_LONG
                ).show()
                persistAssistiveBall(false)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleOwner = this
        // Some OEM skins (e.g. MIUI) force-dark light-themed apps even when the
        // theme opts out; disabling on the decorView covers those cases too.
        window.decorView.isForceDarkAllowed = false
        settingsRepository = SettingsRepository(this)
        samosaAuthManager = SamosaAuthManager(applicationContext, settingsRepository)
        // Any request that finds the Samosa session over tells the user and brings
        // the sign-in button back, including ones with no 401 callback of their own.
        com.gotcha.auth.SamosaSession.current?.onSignedOut = { reason ->
            runOnUiThread { showSamosaSignedOut(reason) }
        }
        // Gotcha may have been restarted while the browser was open, so the
        // sign-in link can arrive here as well as in onNewIntent.
        handleSamosaRedirect(intent)
        openChatRequested = intent?.getBooleanExtra(EXTRA_OPEN_CHAT, false) == true
        openedFromBall = intent?.getBooleanExtra(EXTRA_FROM_ASSISTIVE_BALL, false) == true
        handleNotificationIntent(intent)

        // A fresh install has had no boot or update broadcast yet, so the
        // notification alarms are armed here too. Re-arming is idempotent.
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { LocalNotificationScheduler.scheduleAll(applicationContext) }
            // An alarm already past fires at once, so a task due while Gotcha could
            // not run it gets its turn now (issue #132).
            runCatching { ScheduledTaskScheduler.reschedule(applicationContext) }
            // Re-arming pushes the 4-hour check back, so someone who opens Gotcha
            // more often than that would never reach the update check through the
            // alarm alone. It limits itself to about twice a day (issue #126).
            runCatching { runUpdateCheck(applicationContext) }
        }

        // Tools report what they need the moment they need it. A special-access
        // marker opens the Settings screen that grants it; a runtime permission
        // travels through the view model instead, as a pending ask the dialog in
        // GotchaApp answers.
        lifecycleScope.launch {
            chatViewModel.permissionRequests.collect { permission ->
                handlePermissionRequest(permission)
            }
        }

        // An inbox entry added after onResume read the badge (issue #105).
        lifecycleScope.launch {
            chatViewModel.inboxChanges.collect {
                inboxUnread = withContext(Dispatchers.IO) { localNotificationStore.unreadCount() }
            }
        }

        // Collect exported chat content and launch a share sheet
        lifecycleScope.launch {
            chatViewModel.exportContent.collect { markdown ->
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, markdown)
                    putExtra(Intent.EXTRA_SUBJECT, "Gotcha Chat Export")
                }
                startActivity(Intent.createChooser(shareIntent, "Share Chat Export"))
            }
        }

        // Nothing is requested at launch. Every runtime permission is asked for
        // at the moment a tool reaches for it, with a sentence saying why, and
        // can be pre-granted or taken back in Settings › Permissions. The
        // MediaProjection token is on demand for a second reason: it dies with
        // the process and is single-use on API 34, so a launch-time prompt would
        // re-fire on every cold start — see "special:screenshot_consent" below.

        appearance = settingsRepository.load().appearance()
        applyLaunchBackground()

        // First-launch / re-acceptance gate. Stored version is whatever the user
        // last agreed to; if it doesn't match the current LEGAL_VERSION (or is
        // empty), the consent dialog shows and the rest of the app waits behind
        // it. The dialog itself is mounted in [GotchaApp]; this only seeds the
        // initial state for the activity.
        legalAcceptedVersion = settingsRepository.load().legalAcceptedVersion

        setContent {
            GotchaTheme(skinId = appearance.skinId) {
                val tour = rememberTourHost(
                    repository = settingsRepository,
                    ready = legalAcceptedVersion == LEGAL_VERSION
                )
                CompositionLocalProvider(
                    LocalTourAnchors provides tour.anchors,
                    LocalUpsell provides openUpsell
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background
                    ) {
                        // The wallpaper sits under everything; an opaque skin draws
                        // nothing here and the Surface above remains the whole story.
                        SkinBackdrop(Modifier.fillMaxSize())
                        GotchaApp(tour)
                        // Above the navigation host, so every screen underneath
                        // stays unaware it is being toured — all any of them
                        // contribute is a tourAnchor on the control worth pointing at.
                        TourOverlay(controller = tour.controller)
                    }
                }
                // The launch video over everything, content initializing
                // underneath it. Back skips it rather than quitting: nobody
                // asked to leave, they asked to get in faster.
                if (showSplash) {
                    BackHandler { showSplash = false }
                    SplashVideoOverlay(
                        contentReady = splashContentReady,
                        onFinished = { showSplash = false },
                        // The overlay has mounted, so a rotation from here
                        // opens straight into the app instead of replaying
                        // the video.
                        onStarted = { SplashGate.played = true }
                    )
                }
            }
        }
        window.decorView.post { splashContentReady = true }
    }

    /**
     * Opens the system screen that grants the special access a tool reported.
     * Runtime permissions do not come through here — they are asked for in
     * place, from the rationale dialog mounted in [GotchaApp].
     */
    private fun handlePermissionRequest(permission: String) {
        when (permission) {
            ToolResult.WRITE_SETTINGS -> startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
            ToolResult.USAGE_ACCESS -> startActivity(
                Intent(AndroidSettings.ACTION_USAGE_ACCESS_SETTINGS)
            )
            ToolResult.DND_ACCESS -> startActivity(
                Intent(AndroidSettings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            )
            ToolResult.ACCESSIBILITY_ACCESS -> startActivity(
                Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)
            )
            ToolResult.NOTIFICATION_LISTENER_ACCESS -> startActivity(
                Intent(AndroidSettings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            )
            ToolResult.ALL_FILES_ACCESS -> startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            ToolResult.OVERLAY_ACCESS -> startActivity(
                Intent(
                    AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            ToolResult.DEVICE_ADMIN -> startActivity(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).putExtra(
                    DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                    GotchaDeviceAdminReceiver.componentName(this)
                ).putExtra(
                    DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                    "Gotcha uses device administration to lock the screen, enforce " +
                        "password policy, and disable the camera when you ask it to."
                )
            )
            ToolResult.VPN_CONSENT -> VpnService.prepare(this)?.let {
                startActivity(it)
            } ?: Toast.makeText(
                this,
                "VPN already authorized — ask the assistant again.",
                Toast.LENGTH_SHORT
            ).show()
            "special:screenshot_consent" -> {
                val suppressed = settingsRepository.prefs
                    .getBoolean(KEY_SUPPRESS_MEDIA_PROJECTION_PROMPT, false)
                if (!suppressed) {
                    val mpManager = getSystemService(
                        Context.MEDIA_PROJECTION_SERVICE
                    ) as android.media.projection.MediaProjectionManager
                    mediaProjectionLauncher.launch(mpManager.createScreenCaptureIntent())
                }
            }
            ToolResult.HEALTH_CONNECT -> requestHealthConnect()
            ToolResult.TERMUX_ACCESS -> requestTermuxAccess()
            // Runtime permissions don't arrive here: they come through
            // ChatViewModel's pendingPermission, which the dialog below reads,
            // so the ask survives a rotation while it is on screen.
            else -> Unit
        }
    }

    /** "Continue" on the rationale dialog: raise the system prompt for [ask]. */
    private fun requestRuntimePermission(ask: PermissionAsk) {
        // Already granted (the user may have switched it on in Settings while the
        // dialog sat there): answer straight away, no system prompt needed.
        if (ContextCompat.checkSelfPermission(this, ask.permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            chatViewModel.onPermissionResult(true)
            return
        }
        requestedPermission = ask
        runtimePermissionLauncher.launch(ask.permission)
    }

    /**
     * The mic button. Every speech-to-text provider records through the
     * microphone, so a missing grant is asked for here rather than failing
     * inside the view model; with no provider set there's nothing to ask for
     * and the view model says so.
     */
    private fun startListeningWithMic() {
        val needsMic = settingsRepository.load().sttProvider != AudioProvider.NONE
        val granted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (needsMic && !granted) {
            askMicPermission = true
        } else {
            chatViewModel.startListening()
        }
    }

    /** "Not now": the tool's own error message stands, and nothing is asked again this turn. */
    private fun declineRuntimePermission() {
        chatViewModel.onPermissionResult(false)
    }

    /**
     * Grants Termux command access. Two steps, and only the first is ours: the runtime
     * permission, then Termux's own `allow-external-apps` property, which lives in Termux's
     * private storage and can only be set inside Termux.
     */
    private fun requestTermuxAccess() {
        val granted = ContextCompat.checkSelfPermission(this, TermuxShellBackend.PERMISSION_RUN_COMMAND) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) {
            openTermuxForExternalApps()
        } else {
            termuxPermissionLauncher.launch(TermuxShellBackend.PERMISSION_RUN_COMMAND)
        }
    }

    /** Opens Termux with the one manual step spelled out; no-op if Termux is not installed. */
    private fun openTermuxForExternalApps() {
        val launch = packageManager.getLaunchIntentForPackage(TermuxShellBackend.TERMUX_PACKAGE)
        if (launch == null) {
            Toast.makeText(this, "Termux is not installed — install it from F-Droid.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(
            this,
            "In Termux, add `allow-external-apps=true` to ~/.termux/termux.properties, then restart Termux.",
            Toast.LENGTH_LONG
        ).show()
        startActivity(launch)
    }

    /**
     * Opens Health Connect's permission screen, or the nearest thing that can
     * actually be resolved on this device. Never crashes: the intent is chosen
     * by [com.gotcha.tools.healthConnectPermissionIntent], which only returns
     * something with a resolver, and the launch itself goes through the
     * activity-result launcher.
     */
    private fun requestHealthConnect() {
        if (androidx.health.connect.client.HealthConnectClient.getSdkStatus(this) !=
            androidx.health.connect.client.HealthConnectClient.SDK_AVAILABLE
        ) {
            Toast.makeText(
                this,
                "Health Connect is not available — install or update it from the Play Store.",
                Toast.LENGTH_LONG
            ).show()
        }
        com.gotcha.tools.healthConnectPermissionIntent(this)?.let { healthConnectLauncher.launch(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_CHAT, false)) {
            openChatRequested = true
        }
        if (intent.getBooleanExtra(EXTRA_FROM_ASSISTIVE_BALL, false)) {
            openedFromBall = true
        }
        handleSamosaRedirect(intent)
        handleNotificationIntent(intent)
    }

    /** Finishes a website sign-in when [intent] is the account website's sign-in link. */
    private fun handleSamosaRedirect(intent: Intent?) {
        val uri = intent?.data ?: return
        if (!SamosaAuthManager.isSignInRedirect(uri)) return
        // Consumed: a recreation must not replay a code that is already spent.
        intent.data = null
        lifecycleScope.launch {
            val outcome = samosaAuthManager.handleRedirect(uri)
            if (outcome is SamosaRedirectOutcome.Finished) showFinishedSamosaSignIn(outcome.result)
        }
    }

    /** Reports a website sign-in that no screen was waiting for. */
    private fun showFinishedSamosaSignIn(result: SamosaSignInResult) {
        when (result) {
            is SamosaSignInResult.Success -> {
                chatViewModel.refreshSettings()
                Toast.makeText(this, getString(R.string.samosa_signed_in_as, result.email), Toast.LENGTH_LONG).show()
                samosaWelcome = result
            }
            is SamosaSignInResult.Error -> Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
            SamosaSignInResult.Cancelled -> Unit
        }
    }

    override fun onPause() {
        super.onPause()
        samosaReturnCheck?.cancel()
        samosaAuthManager.onHostPaused()
    }

    private fun handleNotificationIntent(intent: Intent?) {
        intent?.getStringExtra(ChatCompletionNotifier.EXTRA_OPEN_SESSION_ID)?.let { id ->
            openSessionRequested = id
            // Consumed: a later recreation must not reopen this chat over the user's choice.
            intent.removeExtra(ChatCompletionNotifier.EXTRA_OPEN_SESSION_ID)
        }
        intent?.getStringExtra(LocalNotifier.EXTRA_DRAFT_PROMPT)?.let { prompt ->
            val mode = runCatching {
                AgentMode.valueOf(intent.getStringExtra(LocalNotifier.EXTRA_DRAFT_MODE).orEmpty())
            }.getOrDefault(AgentMode.MONITOR)
            openDraftRequested = NotificationTarget.Draft(prompt, mode)
            // Consumed, as above: a recreation must not open another chat.
            intent.removeExtra(LocalNotifier.EXTRA_DRAFT_PROMPT)
        }
        intent?.getStringExtra(ScheduledTaskNotifier.EXTRA_RUN_TASK_ID)?.let { taskId ->
            // Consumed, as above: a recreation must not run the task again.
            intent.removeExtra(ScheduledTaskNotifier.EXTRA_RUN_TASK_ID)
            runScheduledTask(taskId)
        }
        if (intent?.getBooleanExtra(LocalNotifier.EXTRA_OPEN_UPDATE, false) == true) {
            openUpdateRequested = true
            intent.removeExtra(LocalNotifier.EXTRA_OPEN_UPDATE)
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_SPEECH_SETTINGS, false) == true) {
            openSpeechSettingsRequested = true
            intent.removeExtra(EXTRA_OPEN_SPEECH_SETTINGS)
        }
        intent?.getStringExtra(LocalNotificationStore.EXTRA_INBOX_ENTRY_ID)?.let { entryId ->
            intent.removeExtra(LocalNotificationStore.EXTRA_INBOX_ENTRY_ID)
            lifecycleScope.launch(Dispatchers.IO) {
                localNotificationStore.markRead(entryId)
                inboxUnread = localNotificationStore.unreadCount()
            }
        }
        val title = intent?.getStringExtra(NotificationDispatcher.EXTRA_NOTIFICATION_TITLE)
        val body = intent?.getStringExtra(NotificationDispatcher.EXTRA_NOTIFICATION_BODY)
        if (!title.isNullOrBlank() || !body.isNullOrBlank()) {
            val notifyId = intent?.getIntExtra(NotificationDispatcher.EXTRA_NOTIFICATION_ID, -1) ?: -1
            val url = intent?.getStringExtra(NotificationDispatcher.EXTRA_NOTIFICATION_URL)
            if (notifyId != -1) {
                NotificationManagerCompat.from(this).cancel(notifyId)
            }
            notificationPayload = NotificationPayload(
                id = notifyId,
                title = title.orEmpty(),
                body = body.orEmpty(),
                url = url
            )
        }
    }

    /**
     * A tap on a scheduled task's "tap to run" notification (issue #132): the
     * task runs now, and its chat opens to show it working.
     */
    private fun runScheduledTask(taskId: String) {
        ScheduledTaskNotifier(this).cancel(taskId)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { ScheduledTaskRuns.runNow(application, taskId) }
            when (result) {
                is ScheduledStart.Started -> openSessionRequested = result.sessionId
                ScheduledStart.Busy ->
                    Toast.makeText(this@MainActivity, R.string.scheduled_run_now_busy, Toast.LENGTH_LONG).show()
                ScheduledStart.Queued ->
                    Toast.makeText(this@MainActivity, R.string.scheduled_run_now_queued, Toast.LENGTH_LONG).show()
                is ScheduledStart.Failed ->
                    Toast.makeText(this@MainActivity, result.detail, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        chatViewModel.setForeground(true)
        // Catch up on a change made while stopped, then follow later ones.
        syncAppearance()
        com.gotcha.data.settingsChangeNotifier(this).registerOnSharedPreferenceChangeListener(appearanceListener)
    }

    /**
     * Goes where an inbox entry points (issue #100): its chat, a new chat with
     * its prompt drafted, or home. A server message reopens in the same dialog
     * its system notification opens.
     */
    private fun openInboxEntry(entry: InboxEntry, goTo: (Route) -> Unit) {
        goTo(Route.HOME)
        if (entry.categoryOrNull == NotificationCategory.SERVER) {
            notificationPayload = NotificationPayload(id = -1, title = entry.title, body = entry.body, url = entry.url)
            return
        }
        when (val target = entry.target) {
            is NotificationTarget.Chat -> openSessionRequested = target.sessionId
            is NotificationTarget.Draft -> openDraftRequested = target
            NotificationTarget.Update -> openUpdateRequested = true
            NotificationTarget.Home -> Unit
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the browser without the sign-in link means the user closed it.
        samosaReturnCheck?.cancel()
        samosaReturnCheck = lifecycleScope.launch {
            kotlinx.coroutines.delay(SamosaAuthManager.RETURN_GRACE_MS)
            samosaAuthManager.onHostSettled()
        }
        checkForNewProPlan()
        // What the inactivity reminder counts from, and the inbox badge (issue #100).
        lifecycleScope.launch(Dispatchers.IO) {
            localNotificationStore.setLastOpenedAt(System.currentTimeMillis())
            inboxUnread = localNotificationStore.unreadCount()
        }
        // Server-driven notifications — fetch fresh if the cached value is
        // older than 6h. The dispatcher itself no-ops when the user has the
        // toggle off, so calling it on every resume is safe.
        lifecycleScope.launch {
            try {
                val settings = settingsRepository.load()
                val dispatcher = ServerMessages.create(
                    context = this@MainActivity,
                    settings = settings,
                    onUnauthorized = { onSamosaUnauthorized() }
                )
                ServerMessages.syncIfStale(
                    dispatcher = dispatcher,
                    enabled = settings.serverMessagesEnabled
                )
                // Persist the store's lastFetchedAt so Settings → Notifications
                // shows a correct "Last synced: …" line on next open, even if
                // the user never tapped Sync now.
                val fresh = dispatcher.lastFetchedAt()
                if (fresh > 0L && fresh != settings.serverMessagesLastFetchedAt) {
                    settingsRepository.save(settings.copy(serverMessagesLastFetchedAt = fresh))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Server messages are best-effort; never surface errors.
            }
        }
    }

    /**
     * Back from the account website after "Get Pro": asks for the plan at once rather than at
     * the next daily check, and welcomes the user when it is Pro now.
     */
    private fun checkForNewProPlan() {
        val startedAt = upsellStore.upgradeStartedAt()
        if (startedAt == 0L) return
        val now = System.currentTimeMillis()
        if (now - startedAt !in 0 until Upsell.UPGRADE_CHECK_WINDOW_MS) {
            upsellStore.setUpgradeStartedAt(0L)
            return
        }
        // The forced ask skips the rest after an unanswered one, so it is spaced out by hand:
        // switching apps back and forth must not send a request on every return.
        if (now - lastProPlanCheckAt in 0 until PRO_PLAN_CHECK_GAP_MS) return
        lastProPlanCheckAt = now
        lifecycleScope.launch {
            ShellEntitlement.refresh(this@MainActivity, force = true)
            val audience = Upsell.audience(this@MainActivity, settingsRepository.load())
            if (audience == UpsellAudience.NONE && ShellEntitlement.knownTier(this@MainActivity) != null) {
                upsellStore.setUpgradeStartedAt(0L)
                showProWelcome = true
            }
        }
    }

    /**
     * Start or stop the assistive-ball foreground service. Returns the resulting
     * enabled state. When enabling without the overlay permission, deep-links the user
     * to grant it and leaves the ball disabled (they can toggle again afterwards).
     */
    private fun setAssistiveBall(enabled: Boolean): Boolean {
        if (enabled) {
            if (!AndroidSettings.canDrawOverlays(this)) {
                startActivity(
                    Intent(
                        AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                Toast.makeText(
                    this,
                    "Allow \"Display over other apps\", then turn the ball on again.",
                    Toast.LENGTH_LONG
                ).show()
                persistAssistiveBall(false)
                return false
            }
            // Microphone-type foreground services throw SecurityException
            // without RECORD_AUDIO (issue #148): ask first, start on grant.
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                askBallMicPermission = true
                persistAssistiveBall(false)
                return false
            }
            startForegroundService(AssistiveBallService.startIntent(this))
            persistAssistiveBall(true)
            return true
        } else {
            startService(AssistiveBallService.stopIntent(this))
            persistAssistiveBall(false)
            return false
        }
    }

    private fun persistAssistiveBall(enabled: Boolean) {
        val current = settingsRepository.load()
        // The wake word runs inside the ball service, so switching the ball off
        // must also switch the wake word off — otherwise the wake-word setting
        // stays on and silently inert while the ball is off.
        settingsRepository.save(
            if (enabled) {
                current.copy(assistiveBallEnabled = true)
            } else {
                current.copy(assistiveBallEnabled = false, wakeWordEnabled = false)
            }
        )
    }

    /** Any Samosa 401 (LLM or audio) clears the session and refreshes the
     *  ChatViewModel so the UI reflects the unauthenticated state. */
    fun onSamosaUnauthorized() {
        // The session already ended and the user was told (see showSamosaSignedOut).
        if (com.gotcha.auth.SamosaSession.current?.tokens()?.accessToken.isNullOrBlank()) return
        val current = settingsRepository.load()
        val samosaUsed = current.provider == com.gotcha.data.LlmProvider.SAMOSA_AI
        val samosaToken = current.samosaSessionToken
        if (!samosaUsed && samosaToken.isBlank()) {
            // No Samosa session to invalidate — bail.
            return
        }
        settingsRepository.clearSamosaSession()
        // A banned account cannot sign in again, so "sign in again" would send the user in a circle.
        val message = when (com.gotcha.auth.SamosaSession.current?.consumeSignOutReason()) {
            com.gotcha.auth.SignOutReason.BANNED ->
                getString(R.string.samosa_auth_this_account_is_disabled_contact)
            com.gotcha.auth.SignOutReason.DEACTIVATED -> getString(R.string.samosa_session_deactivated)
            else -> getString(R.string.samosa_session_ended)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        chatViewModel.refreshSettings()
        // An open Settings page shows the sign-in button again.
        samosaAuthManager.notifySessionChanged()
    }

    /** Tells the user their Samosa session ended and refreshes what shows it. */
    private fun showSamosaSignedOut(reason: com.gotcha.auth.SignOutReason) {
        val message = when (reason) {
            com.gotcha.auth.SignOutReason.BANNED ->
                getString(R.string.samosa_auth_this_account_is_disabled_contact)
            com.gotcha.auth.SignOutReason.DEACTIVATED -> getString(R.string.samosa_session_deactivated)
            com.gotcha.auth.SignOutReason.EXPIRED -> getString(R.string.samosa_session_ended)
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        chatViewModel.refreshSettings()
        samosaAuthManager.notifySessionChanged()
    }

    override fun onStop() {
        super.onStop()
        chatViewModel.setForeground(false, recreating = isChangingConfigurations)
        com.gotcha.data.settingsChangeNotifier(this).unregisterOnSharedPreferenceChangeListener(appearanceListener)
    }

    @Composable
    private fun GotchaApp(tour: TourHost) {
        val state by chatViewModel.uiState.collectAsState()
        val sessions by chatViewModel.sessions.collectAsState()
        val liveTokenBySession by chatViewModel.liveTokenBySession.collectAsState()
        val chatTransferState by chatViewModel.chatTransfer.collectAsState()
        val chatTransfer = rememberChatTransfer(chatViewModel)

        val initial = remember { settingsRepository.load() }

        // A fresh install has the tour to run, and the tour walks the user to the
        // API key itself — so it, not this, decides where they start. Only an
        // install that has already seen the tour and is still unconfigured gets
        // dropped straight on the page holding the key and model.
        val unconfigured = remember { !initial.isConfigured && !tour.willRun }
        // Saveable like settingsPage, so a configuration change (the phone's
        // language, a rotation, dark mode) puts the user back on the screen they
        // were on rather than on Home with a stale settings page waiting.
        var currentRoute by rememberSaveable {
            mutableStateOf(if (unconfigured) Route.SETTINGS else Route.HOME)
        }
        var settingsPage by rememberSaveable {
            mutableStateOf(if (unconfigured) SettingsPage.AI_CONFIG else null)
        }
        // Where Account (and Connectors) go back to: the drawer opens them from
        // chat, Settings from its own list, and Back should retrace either path.
        var accountReturnRoute by rememberSaveable { mutableStateOf(Route.HOME) }
        // The chat whose assets ChatAssetsScreen shows; set on the tap that
        // navigates there, alongside the route, like settingsPage is for Settings.
        var assetsSessionId by rememberSaveable { mutableStateOf<String?>(null) }
        // The field a settings search result opened settingsPage on. Only that
        // tap sets it; every other way of changing page clears it, so it can't
        // outlive the visit it was meant for. Deliberately not saveable: after a
        // rotation the page is back where it was, and a replayed highlight would
        // point at something the user has already been shown.
        var settingsHighlight by remember { mutableStateOf<String?>(null) }
        // About runs its update check on arrival once, after an update notification's tap.
        // Not saveable either: a rotation must not check again.
        var checkUpdateOnOpen by remember { mutableStateOf(false) }
        var assistiveBallOn by remember { mutableStateOf(initial.assistiveBallEnabled) }
        var showFeedbackSheet by remember { mutableStateOf(false) }
        var showReferralInviteDialog by remember { mutableStateOf(false) }
        // Saveable, so a rotation keeps the "Enjoying Gotcha?" ask on screen
        // rather than losing one that has already started its cooldown.
        var showStarPrompt by rememberSaveable { mutableStateOf(false) }
        // At most one ask per launch, whatever its cooldown says.
        var starPromptShownThisLaunch by rememberSaveable { mutableStateOf(false) }
        var referralPrefillCode by remember { mutableStateOf<String?>(null) }
        var referralClaimBusy by remember { mutableStateOf(false) }
        var referralClaimError by remember { mutableStateOf<String?>(null) }
        // A first sign-in offers the invite-code dialog while the claim window is open.
        val offerInviteCode: (SamosaSignInResult.Success) -> Unit = { r ->
            if (r.isNewUser && r.user?.referral?.canClaim == true) {
                referralPrefillCode = ReferralClipboardHelper.getReferralFromClipboard(this@MainActivity)
                referralClaimError = null
                showReferralInviteDialog = true
            }
        }
        LaunchedEffect(samosaWelcome) {
            samosaWelcome?.let { r ->
                samosaWelcome = null
                offerInviteCode(r)
            }
        }
        val toSamosaSignInResult: (SamosaSignInResult) -> Result<Pair<String, String>> = { r ->
            when (r) {
                is SamosaSignInResult.Success -> {
                    // Token is already persisted by the auth manager.
                    val token = settingsRepository.load().samosaSessionToken
                    chatViewModel.refreshSettings()
                    offerInviteCode(r)
                    Result.success(r.email to token)
                }
                is SamosaSignInResult.Cancelled ->
                    Result.failure(Exception(getString(R.string.samosa_sign_in_cancelled)))
                is SamosaSignInResult.Error ->
                    Result.failure(Exception(r.message))
            }
        }
        val drawerState = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()

        val goToPlace: (TourPlace) -> Unit = { place ->
            val (route, page) = routeForTourPlace(place)
            currentRoute = route
            settingsPage = page
            settingsHighlight = null
            scope.launch {
                if (place == TourPlace.CHAT_DRAWER) drawerState.open() else drawerState.close()
            }
        }
        val startTour = {
            goToPlace(TourPlace.CHAT)
            tour.controller.start()
        }

        TourNavigation(
            host = tour,
            place = tourPlaceOf(currentRoute, settingsPage, drawerState.isOpen),
            goToPlace = goToPlace
        )

        LaunchedEffect(Unit) { chatViewModel.refreshSettings() }

        // The "Enjoying Gotcha?" ask and the occasional Samosa AI / Pro one, only
        // while the user is idle on Home with nothing else in front of them. Any
        // of that changing cancels the wait. At most one of the two per launch.
        var upsellShownThisLaunch by rememberSaveable { mutableStateOf(false) }
        val homeQuiet = !starPromptShownThisLaunch && !upsellShownThisLaunch &&
            upsellRequest == null && !showProWelcome &&
            legalAcceptedVersion == LEGAL_VERSION &&
            !tour.controller.isRunning &&
            currentRoute == Route.HOME &&
            !drawerState.isOpen &&
            !state.isBusy &&
            state.pendingPermission == null &&
            state.pendingConfirmation == null &&
            state.pendingForegroundControl == null &&
            state.pendingQuestion == null &&
            !state.askNotificationPermission &&
            !askMicPermission &&
            !askBallMicPermission &&
            blockedPermissionAsk == null &&
            chatTransferState == ChatTransferState.Idle &&
            !showFeedbackSheet &&
            !showReferralInviteDialog &&
            notificationPayload == null &&
            sharePoster.runs == null
        val starPromptQuiet = homeQuiet
        val starPromptStillQuiet by rememberUpdatedState(starPromptQuiet)
        LaunchedEffect(starPromptQuiet) {
            if (!starPromptQuiet) return@LaunchedEffect
            val installedAt = runCatching {
                packageManager.getPackageInfo(packageName, 0).firstInstallTime
            }.getOrDefault(System.currentTimeMillis())
            // Restarted on every return to the foreground, so the wait is idle
            // time on a visible Home. It also waits out a due time still ahead,
            // so an app left open across it asks without a relaunch.
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val dueAt = starPromptDueAt(
                    installedAt = installedAt,
                    lastShownAt = starPrompt.lastShownAt(),
                    dismissals = starPrompt.dismissals(),
                    answered = starPrompt.answered()
                ) ?: return@repeatOnLifecycle
                delay(maxOf(STAR_PROMPT_DELAY_MS, dueAt - System.currentTimeMillis()))
                // Something that opened this frame hasn't cancelled the wait yet. The launch flags
                // are read directly, not through the remembered quiet, which only updates on the
                // next recomposition: the other prompt may have woken in this same frame.
                if (!starPromptStillQuiet || upsellShownThisLaunch) return@repeatOnLifecycle
                starPrompt.markShown(System.currentTimeMillis())
                starPromptShownThisLaunch = true
                showStarPrompt = true
            }
        }

        // The occasional Samosa AI / Pro dialog, under the same quiet as the star
        // ask and paced by [Upsell.dialogDueAt]: after a few good tasks, weekly at
        // most, and never right after the star ask.
        val upsellStillQuiet by rememberUpdatedState(homeQuiet && !showStarPrompt)
        LaunchedEffect(homeQuiet && !showStarPrompt) {
            if (!(homeQuiet && !showStarPrompt)) return@LaunchedEffect
            val installedAt = runCatching {
                packageManager.getPackageInfo(packageName, 0).firstInstallTime
            }.getOrDefault(System.currentTimeMillis())
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val audience = Upsell.audience(this@MainActivity, settingsRepository.load())
                val dueAt = Upsell.dialogDueAt(
                    audience = audience,
                    installedAt = installedAt,
                    lastShownAt = upsellStore.lastShownAt(),
                    dismissals = upsellStore.dismissals(audience),
                    successfulRuns = upsellStore.successfulRuns(),
                    starPromptShownAt = starPrompt.lastShownAt()
                ) ?: return@repeatOnLifecycle
                delay(maxOf(STAR_PROMPT_DELAY_MS, dueAt - System.currentTimeMillis()))
                // As above: the star ask may have opened in this same frame.
                if (!upsellStillQuiet || starPromptShownThisLaunch) return@repeatOnLifecycle
                upsellStore.markShown(System.currentTimeMillis())
                upsellShownThisLaunch = true
                upsellRequest = audience to UpsellReason.VALUE
            }
        }

        // Keep the drawer's session list fresh: on open, and after a run finishes
        // (picks up the auto-generated title once the first exchange is saved).
        LaunchedEffect(drawerState.isOpen) {
            if (drawerState.isOpen) chatViewModel.refreshSessions()
        }
        LaunchedEffect(state.isBusy) {
            if (!state.isBusy) chatViewModel.refreshSessions()
        }

        // Track the service's real state so the toggle updates when the ball is
        // hidden from its own overlay menu (which stops the service directly).
        LaunchedEffect(Unit) {
            AssistiveBallService.isRunning.collect { running ->
                assistiveBallOn = running
            }
        }

        // A tapped task-finished notification: show exactly that chat.
        LaunchedEffect(openSessionRequested) {
            openSessionRequested?.let { id ->
                currentRoute = Route.HOME
                chatViewModel.openSessionFromNotification(id)
                openSessionRequested = null
            }
        }

        // A tapped daily tip: a new chat, in the tip's mode, with its prompt drafted.
        LaunchedEffect(openDraftRequested) {
            openDraftRequested?.let { draft ->
                currentRoute = Route.HOME
                chatViewModel.startChatFromTip(draft.prompt, draft.mode)
                openDraftRequested = null
            }
        }

        // A tapped update notification: About, which checks and offers the download.
        LaunchedEffect(openUpdateRequested) {
            if (openUpdateRequested) {
                currentRoute = Route.SETTINGS
                settingsPage = SettingsPage.ABOUT
                settingsHighlight = null
                checkUpdateOnOpen = true
                openUpdateRequested = false
            }
        }

        LaunchedEffect(openSpeechSettingsRequested) {
            if (openSpeechSettingsRequested) {
                currentRoute = Route.SETTINGS
                settingsPage = SettingsPage.SPEECH
                settingsHighlight = null
                openSpeechSettingsRequested = false
            }
        }

        // Honor the assistive ball's "Open Chat" option.
        LaunchedEffect(openChatRequested) {
            if (openChatRequested) {
                currentRoute = Route.HOME
                openChatRequested = false
            }
        }

        // Opened via the assistive ball: return to any running chat, or default a
        // fresh chat to Operator (ball-initiated chats are Operator by design).
        LaunchedEffect(openedFromBall) {
            if (openedFromBall) {
                currentRoute = Route.HOME
                chatViewModel.onOpenedFromAssistiveBall()
                openedFromBall = false
            }
        }

        // Read on each opening, so a sign-in or a new plan shows the next time.
        val drawerUpsellAudience = remember(drawerState.isOpen) {
            Upsell.audience(this@MainActivity, settingsRepository.load())
        }

        // The drawer's account row: re-read whenever the session changes
        // (sign-in, log out, an expired token, or the profile name arriving).
        var accountSession by remember { mutableStateOf(settingsRepository.load()) }
        LaunchedEffect(Unit) {
            samosaAuthManager.sessionChanges.collect { accountSession = settingsRepository.load() }
        }
        LaunchedEffect(currentRoute) { accountSession = settingsRepository.load() }
        val drawerAccountName = if (accountSession.samosaSessionToken.isBlank()) {
            null
        } else {
            accountDisplayName(accountSession.samosaDisplayName, accountSession.samosaEmail)
                ?: androidx.compose.ui.res.stringResource(R.string.account_fallback_name)
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            // Deep enough that the floating panel reads as above the app.
            scrimColor = Color.Black.copy(alpha = 0.4f),
            gesturesEnabled = (currentRoute == Route.HOME || drawerState.isOpen) &&
                legalAcceptedVersion == LEGAL_VERSION,
            drawerContent = {
                AppDrawerContent(
                    sessions = sessions,
                    activeSessionId = state.activeSessionId,
                    onNewChat = {
                        scope.launch { drawerState.close() }
                        chatViewModel.openSession(null)
                        currentRoute = Route.HOME
                    },
                    onSessionClick = { id ->
                        scope.launch { drawerState.close() }
                        chatViewModel.openSession(id)
                        currentRoute = Route.HOME
                    },
                    onDeleteSession = chatViewModel::deleteSession,
                    onOpenSettings = {
                        scope.launch { drawerState.close() }
                        currentRoute = Route.SETTINGS
                    },
                    onOpenConnectors = {
                        scope.launch { drawerState.close() }
                        accountReturnRoute = Route.HOME
                        currentRoute = Route.CONNECTORS
                    },
                    onOpenScheduledTasks = {
                        scope.launch { drawerState.close() }
                        currentRoute = Route.SCHEDULED
                    },
                    onOpenSecondBrain = {
                        scope.launch { drawerState.close() }
                        currentRoute = Route.SECOND_BRAIN
                    },
                    upsellAudience = drawerUpsellAudience,
                    onOpenUpsell = {
                        scope.launch { drawerState.close() }
                        openUpsell(UpsellReason.GENERAL)
                    },
                    accountName = drawerAccountName,
                    onOpenAccount = {
                        scope.launch { drawerState.close() }
                        accountReturnRoute = Route.HOME
                        currentRoute = Route.ACCOUNT
                    },
                    maxContextTokens = state.maxContextTokens,
                    activeTokenCount = state.tokenCount,
                    liveTokenBySession = liveTokenBySession
                )
            }
        ) {
            when (currentRoute) {
                Route.SETTINGS -> {
                    BackHandler { currentRoute = Route.HOME }
                    SettingsScreen(
                        load = { settingsRepository.load() },
                        onSave = { mutate ->
                            settingsRepository.save(mutate(settingsRepository.load()))
                            chatViewModel.refreshSettings()
                        },
                        onTestConnection = ::testConnection,
                        onClearLlmCache = {
                            LLMClient(
                                apiKey = "unused",
                                baseUrl = "http://localhost/",
                                context = this@MainActivity
                            ).clearCache()
                        },
                        onClearDebugScreenshots = {
                            com.gotcha.tools.ScreenPerception.clearNavigationDebugFrames(this@MainActivity)
                            com.gotcha.data.GotchaStorage.chatsRoot().listFiles()?.forEach { chatDir ->
                                java.io.File(chatDir, ".debug").deleteRecursively()
                            }
                        },
                        onBack = { currentRoute = Route.HOME },
                        onAppearanceChange = { updated ->
                            appearance = updated.appearance()
                            applyLaunchBackground()
                        },
                        onRefreshAudioModels = { s ->
                            withContext(Dispatchers.IO) {
                                discoverAudioModels(s)
                            }
                        },
                        onRefreshImageModels = { s ->
                            withContext(Dispatchers.IO) {
                                val client = LLMClient(
                                    apiKey = s.effectiveApiKey,
                                    baseUrl = s.effectiveBaseUrl,
                                    model = s.model,
                                    context = this@MainActivity,
                                    apiTimeoutSeconds = s.apiTimeoutSeconds
                                )
                                client.listImageModels()
                            }
                        },
                        onRefreshChatModels = { s ->
                            withContext(Dispatchers.IO) {
                                val client = LLMClient(
                                    apiKey = s.effectiveApiKey,
                                    baseUrl = s.effectiveBaseUrl,
                                    model = s.model,
                                    context = this@MainActivity,
                                    apiTimeoutSeconds = s.apiTimeoutSeconds
                                )
                                client.listModels()
                            }
                        },
                        onFetchAllowedModels = { samosaAuthManager.fetchAllowedModels() },
                        onSamosaSignIn = {
                            toSamosaSignInResult(samosaAuthManager.signIn(this@MainActivity))
                        },
                        onSamosaSignInWithGoogle = if (samosaAuthManager.websiteSignIn && GoogleSignIn.isAvailable) {
                            { toSamosaSignInResult(samosaAuthManager.signInWithGoogle(this@MainActivity)) }
                        } else {
                            null
                        },
                        samosaSessionChanges = samosaAuthManager.sessionChanges,
                        onSyncServerMessages = {
                            val s = settingsRepository.load()
                            if (!s.serverMessagesEnabled) return@SettingsScreen null
                            val dispatcher = ServerMessages.create(
                                context = this@MainActivity,
                                settings = s,
                                onUnauthorized = { onSamosaUnauthorized() }
                            )
                            dispatcher.fetchAndDeliver()
                            // Persist the fresh last-fetched-at so a future
                            // Settings reload reads the same value the screen
                            // is showing, and so a process kill + relaunch
                            // starts from this point.
                            val updated = s.copy(
                                serverMessagesLastFetchedAt = dispatcher.lastFetchedAt()
                            )
                            settingsRepository.save(updated)
                            dispatcher.lastFetchedAt()
                        },
                        onTestVoice = { language, draft -> chatViewModel.testVoice(language, draft) },
                        onCheckAndroidSpeech = { query -> chatViewModel.androidSpeechStatus(query) },
                        packageName = packageName,
                        assistiveBallEnabled = assistiveBallOn,
                        onToggleAssistiveBall = { enabled ->
                            assistiveBallOn = setAssistiveBall(enabled)
                        },
                        onStartTour = { startTour() },
                        onSendFeedback = { showFeedbackSheet = true },
                        onOpenChat = { id ->
                            chatViewModel.openSession(id)
                            currentRoute = Route.HOME
                        },
                        onImportChats = { chatTransfer.startImport() },
                        onBackupAllChats = { chatTransfer.startBackupAll() },
                        accountName = drawerAccountName,
                        onOpenAccount = {
                            accountReturnRoute = Route.SETTINGS
                            currentRoute = Route.ACCOUNT
                        },
                        onOpenConnectors = {
                            accountReturnRoute = Route.SETTINGS
                            currentRoute = Route.CONNECTORS
                        },
                        page = settingsPage,
                        onPageChange = {
                            settingsPage = it
                            settingsHighlight = null
                        },
                        highlightField = settingsHighlight,
                        onHighlightConsumed = { settingsHighlight = null },
                        onOpenSearchResult = { page, field ->
                            settingsPage = page
                            settingsHighlight = field
                        },
                        checkUpdateOnOpen = checkUpdateOnOpen,
                        onUpdateCheckStarted = { checkUpdateOnOpen = false }
                    )
                }
                Route.INBOX -> {
                    BackHandler { currentRoute = Route.HOME }
                    InboxScreen(
                        load = { localNotificationStore.entries() },
                        onOpened = {
                            localNotificationStore.markAllRead()
                            inboxUnread = 0
                        },
                        onClear = { localNotificationStore.clearHistory() },
                        onOpenEntry = { entry -> openInboxEntry(entry) { currentRoute = it } },
                        onBack = { currentRoute = Route.HOME }
                    )
                }
                Route.ACCOUNT -> {
                    val leaveAccount = {
                        chatViewModel.refreshSettings()
                        currentRoute = accountReturnRoute
                    }
                    BackHandler { leaveAccount() }
                    AccountScreen(
                        load = { settingsRepository.load() },
                        onBack = leaveAccount,
                        onSignIn = { toSamosaSignInResult(samosaAuthManager.signIn(this@MainActivity)) },
                        onSignInWithGoogle = if (samosaAuthManager.websiteSignIn && GoogleSignIn.isAvailable) {
                            { toSamosaSignInResult(samosaAuthManager.signInWithGoogle(this@MainActivity)) }
                        } else {
                            null
                        },
                        sessionChanges = samosaAuthManager.sessionChanges,
                        onSignOut = {
                            samosaAuthManager.signOut()
                            chatViewModel.refreshSettings()
                        },
                        onFetchProfile = { samosaAuthManager.fetchUserProfile() },
                        onClaimReferral = { code -> samosaAuthManager.claimReferralCode(code).map { } }
                    )
                }
                Route.CONNECTORS -> {
                    // refreshSettings() on the way out, like every other route: the
                    // enable/disable toggles write disabledConnectors, and the agent
                    // reads it from ChatViewModel's cached Settings.
                    val leaveConnectors = {
                        chatViewModel.refreshSettings()
                        currentRoute = accountReturnRoute
                    }
                    BackHandler { leaveConnectors() }
                    ConnectorsScreen(onBack = leaveConnectors)
                }
                Route.SCHEDULED -> {
                    // Its own route like Connectors, not a Settings deep link:
                    // back from the drawer entry returns to chat, while the
                    // Settings page keeps its own back-to-list behavior.
                    BackHandler { currentRoute = Route.HOME }
                    ScheduledTasksScreen(
                        onBack = { currentRoute = Route.HOME },
                        onOpenChat = { id ->
                            chatViewModel.openSession(id)
                            currentRoute = Route.HOME
                        }
                    )
                }
                Route.SECOND_BRAIN -> {
                    // Reached from the drawer: back returns to chat.
                    BackHandler { currentRoute = Route.HOME }
                    SecondBrainScreen(
                        onBack = { currentRoute = Route.HOME },
                        onStartChat = { prompt, mode ->
                            chatViewModel.startChatFromTip(prompt, mode)
                            currentRoute = Route.HOME
                        }
                    )
                }
                Route.CHAT_ASSETS -> {
                    BackHandler { currentRoute = Route.HOME }
                    // Both are saveable and always set together; a null id
                    // only shows a blank frame rather than navigating mid-compose.
                    assetsSessionId?.let { id ->
                        ChatAssetsScreen(sessionId = id, onBack = { currentRoute = Route.HOME })
                    }
                }
                Route.HOME -> {
                    // Back from an active chat returns to a fresh home (new session,
                    // new greeting); on an empty home the default back exits the app.
                    BackHandler(enabled = state.messages.isNotEmpty() && !state.isBusy) {
                        chatViewModel.openSession(null)
                    }
                    // Bumped when the user flips the switch, so the menu re-reads it.
                    var privacyVersion by remember { mutableStateOf(0) }
                    val chatKeptOut = remember(state.activeSessionId, state.activePersonaId, privacyVersion) {
                        state.activeSessionId
                            ?.let { chatViewModel.isChatKeptOutOfNotifications(it, state.activePersonaId) }
                            ?: false
                    }
                    val protectionsSkipped = state.activeSessionId != null &&
                        state.protectionsSkippedSessionId == state.activeSessionId
                    ChatScreen(
                        state = state,
                        onSend = { text, attachments, isVoiceInput ->
                            chatViewModel.sendMessage(text, attachments, isVoiceInput)
                        },
                        onStop = chatViewModel::stopAgent,
                        onConfirm = chatViewModel::confirmPendingActions,
                        onAnswer = chatViewModel::submitAnswer,
                        onAnswerForegroundControl = chatViewModel::answerForegroundControl,
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onOpenSettings = { currentRoute = Route.SETTINGS },
                        sessionTitle = sessions.firstOrNull { it.id == state.activeSessionId }?.title,
                        onPickFiles = chatViewModel::addAttachments,
                        onRemoveAttachment = chatViewModel::removeAttachment,
                        onSetAttachments = chatViewModel::setAttachments,
                        onSwitchAgent = chatViewModel::switchAgent,
                        onSetAgent = chatViewModel::setAgent,
                        onSetPersona = chatViewModel::setPersona,
                        unreadNotifications = inboxUnread,
                        onOpenInbox = { currentRoute = Route.INBOX },
                        chatKeptOutOfNotifications = chatKeptOut,
                        onSetChatKeptOutOfNotifications = { keptOut ->
                            state.activeSessionId?.let { chatViewModel.setChatKeptOutOfNotifications(it, keptOut) }
                            privacyVersion++
                        },
                        protectionsSkipped = protectionsSkipped,
                        onSetProtectionsSkipped = { on ->
                            state.activeSessionId?.let { chatViewModel.setProtectionsSkipped(it, on) }
                        },
                        onComposerDraftConsumed = chatViewModel::consumeComposerDraft,
                        onDismissUpsell = chatViewModel::dismissUpsell,
                        onSpeak = chatViewModel::speak,
                        onStopSpeaking = chatViewModel::stopSpeaking,
                        onRetrySpeaking = chatViewModel::retrySpeaking,
                        onDismissTtsFailure = chatViewModel::dismissTtsFailure,
                        onOpenVoiceSettings = {
                            settingsPage = SettingsPage.SPEECH
                            settingsHighlight = null
                            currentRoute = Route.SETTINGS
                        },
                        onStartListening = ::startListeningWithMic,
                        onStopRecording = { chatViewModel.stopRecording() },
                        onRetryVoice = chatViewModel::retryVoiceTranscription,
                        onCancelVoice = chatViewModel::cancelVoiceFailure,
                        onUsePartialVoice = chatViewModel::usePartialVoiceTranscript,
                        onVoiceTranscriptConsumed = chatViewModel::consumeVoiceTranscript,
                        onExportChat = chatViewModel::exportChat,
                        onBackupChat = { state.activeSessionId?.let(chatTransfer::startBackup) },
                        onOpenChatAssets = {
                            state.activeSessionId?.let { id ->
                                assetsSessionId = id
                                currentRoute = Route.CHAT_ASSETS
                            }
                        },
                        onReturnToRunning = {
                            state.runningSessionId?.let { chatViewModel.openSession(it) }
                        },
                        onCreateShareCard = {
                            lifecycleScope.launch { sharePoster.open(chatViewModel.activeSessionRunSummaries()) }
                        },
                        onEditMessage = { id, text, attachments ->
                            chatViewModel.editMessage(id, text, attachments)
                        },
                        onRevertMessage = { id -> chatViewModel.revertTo(id) }
                    )
                }
            }
        }

        // Composed last so this innermost enabled handler wins back dispatch:
        // back closes an open drawer before any other navigation. When the
        // legal-consent dialog is up, we swallow back entirely — the only way
        // out is "I agree" (or uninstalling the app), which keeps a fresh
        // install from booting straight into Settings via the back button.
        BackHandler(enabled = drawerState.isOpen) {
            scope.launch { drawerState.close() }
        }
        if (legalAcceptedVersion != LEGAL_VERSION) {
            BackHandler(enabled = true) { /* swallow */ }
        }

        notificationPayload?.let { payload ->
            NotificationDetailDialog(
                payload = payload,
                onDismiss = { notificationPayload = null }
            )
        }

        ChatTransferDialogs(
            controller = chatTransfer,
            state = chatTransferState,
            onConfirmImport = chatViewModel::confirmImport,
            onDismiss = chatViewModel::dismissChatTransfer
        )

        sharePoster.runs?.let { runs ->
            SharePosterSheet(
                runs = runs,
                loading = sharePoster.loading,
                preview = sharePoster.preview,
                error = sharePoster.error,
                onGenerate = sharePoster::generate,
                onShare = { sharePoster.preview?.let { sharePoster.share(it) } },
                onSave = { sharePoster.preview?.let { sharePoster.save(it) } },
                onRegenerate = sharePoster::generate,
                onDismiss = sharePoster::dismiss
            )
        }

        if (showFeedbackSheet) {
            FeedbackSheet(
                onDismiss = { showFeedbackSheet = false },
                onSubmit = { includeAppInfo, includeUsageStats, includeChatLog, includeUserId ->
                    showFeedbackSheet = false
                    lifecycleScope.launch {
                        val url = buildFeedbackPrefillUrl(
                            includeAppInfo,
                            includeUsageStats,
                            includeChatLog,
                            includeUserId
                        )
                        if (url.isBlank()) {
                            Toast.makeText(
                                this@MainActivity,
                                "Feedback form is not configured",
                                Toast.LENGTH_SHORT
                            ).show()
                            return@launch
                        }
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                        } catch (_: Exception) {
                            Toast.makeText(
                                this@MainActivity,
                                "No app can open the feedback form",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            )
        }

        if (showStarPrompt) {
            StarPromptDialog(
                onStar = {
                    showStarPrompt = false
                    starPrompt.markAnswered()
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, GITHUB_REPO_URL, Toast.LENGTH_LONG).show()
                    }
                },
                onFeedback = if (FeedbackChannel.isConfigured()) {
                    {
                        showStarPrompt = false
                        starPrompt.markAnswered()
                        showFeedbackSheet = true
                    }
                } else {
                    null
                },
                onDismiss = {
                    showStarPrompt = false
                    starPrompt.markDismissed()
                }
            )
        }

        upsellRequest?.let { (audience, reason) ->
            UpsellDialog(
                audience = audience,
                reason = reason,
                onAction = {
                    upsellRequest = null
                    if (audience == UpsellAudience.PRO) {
                        upsellStore.setUpgradeStartedAt(System.currentTimeMillis())
                        if (!SamosaDashboard.open(this@MainActivity, SamosaDashboard.Section.BILLING)) {
                            Toast.makeText(
                                this@MainActivity,
                                getString(R.string.samosa_auth_no_browser),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    } else {
                        // AI Configuration, where Samosa AI is chosen and signed in to.
                        scope.launch { drawerState.close() }
                        currentRoute = Route.SETTINGS
                        settingsPage = SettingsPage.AI_CONFIG
                        settingsHighlight = SAMOSA_PROVIDER_FIELD
                    }
                },
                onDismiss = {
                    upsellRequest = null
                    // Only the interrupting dialog counts towards its limit; one the
                    // user opened themselves was their own choice to look.
                    if (reason == UpsellReason.VALUE) upsellStore.markDismissed(audience)
                }
            )
        }

        if (showProWelcome) {
            ProWelcomeDialog(
                onSetUpShell = {
                    showProWelcome = false
                    currentRoute = Route.SETTINGS
                    settingsPage = SettingsPage.LINUX_SHELL
                    settingsHighlight = null
                },
                onDismiss = { showProWelcome = false }
            )
        }

        if (showReferralInviteDialog) {
            ReferralInviteDialog(
                initialCode = referralPrefillCode,
                busy = referralClaimBusy,
                errorMessage = referralClaimError,
                onApply = { code ->
                    referralClaimBusy = true
                    referralClaimError = null
                    lifecycleScope.launch {
                        val claimResult = samosaAuthManager.claimReferralCode(code)
                        claimResult.onSuccess {
                            referralClaimBusy = false
                            showReferralInviteDialog = false
                            Toast.makeText(this@MainActivity, "Bonus credits claimed!", Toast.LENGTH_SHORT).show()
                        }.onFailure { err ->
                            referralClaimBusy = false
                            referralClaimError = err.message ?: "Failed to claim code."
                        }
                    }
                },
                onSkip = {
                    showReferralInviteDialog = false
                    referralClaimError = null
                }
            )
        }

        // A tool just reached for a permission it doesn't have. Shown over
        // whatever screen the user is on, for as long as the engine is waiting
        // on the answer — including across a rotation, since the ask lives in
        // the view model rather than here.
        state.pendingPermission?.let { permission ->
            val ask = remember(permission) { runtimePermissionAsk(permission, this@MainActivity.stringLookup()) }
            PermissionRationaleDialog(
                ask = ask,
                onAllow = { requestRuntimePermission(ask) },
                onDeny = { declineRuntimePermission() }
            )
        }

        if (state.askNotificationPermission) {
            val ask =
                remember {
                    runtimePermissionAsk(
                        android.Manifest.permission.POST_NOTIFICATIONS,
                        this@MainActivity.stringLookup()
                    )
                }
            PermissionRationaleDialog(
                ask = ask,
                onAllow = { notificationPermissionLauncher.launch(ask.permission) },
                onDeny = { chatViewModel.onNotificationPermissionResult(false) }
            )
        }

        if (askBallMicPermission) {
            val ask =
                remember {
                    runtimePermissionAsk(
                        android.Manifest.permission.RECORD_AUDIO,
                        this@MainActivity.stringLookup()
                    )
                }
            PermissionRationaleDialog(
                ask = ask,
                onAllow = {
                    askBallMicPermission = false
                    ballMicPermissionLauncher.launch(ask.permission)
                },
                onDeny = { askBallMicPermission = false }
            )
        }

        if (askMicPermission) {
            val ask =
                remember {
                    runtimePermissionAsk(
                        android.Manifest.permission.RECORD_AUDIO,
                        this@MainActivity.stringLookup()
                    )
                }
            PermissionRationaleDialog(
                ask = ask,
                onAllow = {
                    askMicPermission = false
                    micPermissionLauncher.launch(ask.permission)
                },
                onDeny = { askMicPermission = false }
            )
        }

        blockedPermissionAsk?.let { ask ->
            PermissionBlockedDialog(
                ask = ask,
                packageName = packageName,
                onDismiss = { blockedPermissionAsk = null }
            )
        }

        // First-launch / re-acceptance gate. Non-dismissable while not accepted
        // — the only way out is tapping "I agree." Re-prompted whenever the
        // current LEGAL_VERSION doesn't match the stored acceptance, so a
        // meaningful change to any of the three documents forces re-acceptance
        // on every install.
        if (legalAcceptedVersion != LEGAL_VERSION) {
            LegalConsentDialog(
                onAgree = {
                    val current = settingsRepository.load()
                    settingsRepository.save(
                        current.copy(legalAcceptedVersion = LEGAL_VERSION)
                    )
                    legalAcceptedVersion = LEGAL_VERSION
                }
            )
        }
    }

    /** Cheap "ping" request to validate credentials (Phase 6). */
    private suspend fun testConnection(settings: Settings): Result<String> = runCatching {
        val client = LLMClient(
            apiKey = settings.effectiveApiKey,
            baseUrl = settings.effectiveBaseUrl,
            model = settings.model,
            context = this,
            apiTimeoutSeconds = settings.apiTimeoutSeconds
        )
        val response = client.chat(
            messages = listOf(ChatMessage(role = "user", content = JsonPrimitive("Reply with the single word: pong"))),
            temperature = 0f,
            feature = com.gotcha.telemetry.LlmFeature.CONNECTION_TEST
        )
        response.choices.firstOrNull()?.message?.textContent?. take(60) ?: "empty response"
    }

    /**
     * Gathers the consent-selected feedback pre-fill and builds the form URL.
     * Called on the main dispatcher; the stats/excerpt/user-id work is suspend
     * and offloaded by the underlying helpers. Never throws.
     */
    private suspend fun buildFeedbackPrefillUrl(
        includeAppInfo: Boolean,
        includeUsageStats: Boolean,
        includeChatLog: Boolean,
        includeUserId: Boolean
    ): String {
        val settings = settingsRepository.load()
        val metadata = if (includeAppInfo) {
            FeedbackChannel.deviceMetadata(this)
        } else {
            FeedbackPrefill()
        }
        val userId = if (includeUserId) {
            FeedbackChannel.resolveSamosaUserId(settings.samosaSessionToken, settings.samosaEmail)
                ?: settingsRepository.anonymousFeedbackId()
        } else {
            null
        }
        val stats = if (includeUsageStats) {
            computeFeedbackStats(this).toPrefillText()
        } else {
            null
        }
        val chatLog = if (includeChatLog) {
            FeedbackChannel.recentChatExcerpt(this)
        } else {
            null
        }
        return FeedbackChannel.buildFeedbackUrl(
            metadata.copy(userId = userId, usageStats = stats, chatLog = chatLog)
        )
    }

    private fun discoverAudioModels(s: Settings): AudioModelDiscoveryResult {
        val lookup = stringLookup()
        fun validateBase(provider: AudioProvider, base: String, isTts: Boolean): String? = when (provider) {
            AudioProvider.SAMOSA_AI -> if (base.isBlank()) {
                if (isTts) {
                    getString(R.string.tts_error_samosa_auth)
                } else {
                    getString(R.string.speech_models_config_incomplete)
                }
            } else {
                null
            }
            AudioProvider.API -> when {
                base.isBlank() -> if (isTts) {
                    getString(R.string.tts_error_api_url_missing)
                } else {
                    getString(R.string.speech_models_config_incomplete)
                }
                base.trim().toHttpUrlOrNull() == null -> getString(R.string.speech_api_url_invalid)
                else -> null
            }
            else -> null
        }

        val ttsBase = if (s.ttsProvider.isApiBased()) s.effectiveTtsBaseUrl.trim() else ""
        val sttBase = if (s.sttProvider.isApiBased()) s.effectiveSttBaseUrl.trim() else ""
        val ttsValidation = validateBase(s.ttsProvider, ttsBase, isTts = true)
        val sttValidation = validateBase(s.sttProvider, sttBase, isTts = false)
        val ttsReady = s.ttsProvider.isApiBased() && ttsValidation == null
        val sttReady = s.sttProvider.isApiBased() && sttValidation == null

        fun fetch(base: String, key: String): Result<List<AudioModel>> = AudioApi(
            baseUrl = base,
            apiKey = key,
            timeoutSeconds = AudioApi.DEFAULT_SPEECH_TIMEOUT_SECONDS,
            connectTimeoutSeconds = AudioApi.DEFAULT_SPEECH_CONNECT_TIMEOUT_SECONDS,
            callTimeoutSeconds = AudioApi.DEFAULT_SPEECH_CALL_TIMEOUT_SECONDS,
            onUnauthorized = { this@MainActivity.runOnUiThread { onSamosaUnauthorized() } }
        ).listAudioModelsResult()

        val sharedResult = if (ttsReady && sttReady && ttsBase == sttBase) {
            fetch(ttsBase, s.effectiveTtsApiKey)
        } else {
            null
        }
        val ttsResult = when {
            !ttsReady -> null
            sharedResult != null -> sharedResult
            else -> fetch(ttsBase, s.effectiveTtsApiKey)
        }
        val sttResult = when {
            !sttReady -> null
            sharedResult != null -> sharedResult
            else -> fetch(sttBase, s.effectiveSttApiKey)
        }
        val ttsModels = ttsResult?.getOrNull()?.filter { it.category == ModelCategory.TTS }.orEmpty()
        val sttModels = sttResult?.getOrNull()?.filter { it.category == ModelCategory.STT }.orEmpty()
        val ttsError = ttsValidation ?: ttsResult?.exceptionOrNull()?.let { err ->
            TtsFailures.fromThrowable(err, lookup, provider = s.ttsProvider).message
        }
        val sttError = sttValidation ?: sttResult?.exceptionOrNull()?.let { err ->
            SttFailures.fromThrowable(err, lookup).message
        }
        return AudioModelDiscoveryResult(
            ttsModels = ttsModels,
            sttModels = sttModels,
            ttsError = ttsError,
            sttError = sttError
        )
    }

    companion object {
        /** Intent extra: when true, launch straight into the chat screen. */
        const val EXTRA_OPEN_CHAT = "com.gotcha.OPEN_CHAT"

        /** Intent extra: brought to front by the assistive ball (Operator-origin). */
        const val EXTRA_FROM_ASSISTIVE_BALL = "com.gotcha.FROM_ASSISTIVE_BALL"

        /** Intent extra: open Settings directly on the Voice and speech page. */
        const val EXTRA_OPEN_SPEECH_SETTINGS = "com.gotcha.OPEN_SPEECH_SETTINGS"

        /**
         * SharedPreferences key: when true, skip the on-demand MediaProjection consent
         * prompt so instrumentation never faces the system dialog (test-only).
         */
        const val KEY_SUPPRESS_MEDIA_PROJECTION_PROMPT = "suppress_media_projection_prompt"

        /** How long Home must stay quiet before the "Enjoying Gotcha?" ask appears. */
        private const val STAR_PROMPT_DELAY_MS = 1_500L
        private const val PRO_PLAN_CHECK_GAP_MS = 60_000L

        /** The AI Configuration field a Samosa AI nudge points at: the provider picker. */
        private const val SAMOSA_PROVIDER_FIELD = "settings_llm_provider"

        /** Lifecycle owner for CameraX binding. Set in onCreate, valid while activity lives. */
        @Volatile
        var lifecycleOwner: androidx.lifecycle.LifecycleOwner? = null
            private set
    }
}
