package com.gotcha.ui

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.gotcha.BuildConfig
import com.gotcha.Channel
import com.gotcha.R
import com.gotcha.audio.AndroidSpeechQuery
import com.gotcha.audio.AndroidSpeechStatus
import com.gotcha.audio.AudioLanguageLabels
import com.gotcha.audio.AudioModel
import com.gotcha.audio.AudioModelDiscoveryResult
import com.gotcha.audio.AudioProvider
import com.gotcha.audio.SpeechLanguageCheck
import com.gotcha.audio.VoiceInfo
import com.gotcha.audio.VoiceTestResult
import com.gotcha.auth.ModelAccess
import com.gotcha.data.Settings
import com.gotcha.i18n.Language
import com.gotcha.i18n.StringLookup
import com.gotcha.i18n.stringLookup
import com.gotcha.ui.theme.SkinExposedDropdownMenu
import com.gotcha.upsell.UpsellReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The Speech page: which engines synthesise and transcribe, the models and
 * voices they use, and whether replies are read aloud automatically.
 *
 * The voice language and the transcription language are set here too
 * ([VoiceLanguageSection]), beside the models they have to suit, and the page
 * warns when a model picked here doesn't suit the voice language
 * ([SpeechLanguageCheck], issue #113). The AI reply language, which an unset
 * voice language follows, stays on the Language page.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeechScreen(
    load: () -> Settings,
    onSave: ((Settings) -> Settings) -> Unit,
    onBack: () -> Unit,
    /** The Samosa AI plan's models, or null when nothing is locked; see [com.gotcha.auth.ModelAccess]. */
    onFetchAllowedModels: suspend () -> Set<String>? = { null },
    onRefreshAudioModels: suspend (Settings) -> AudioModelDiscoveryResult = {
        AudioModelDiscoveryResult()
    },
    onSamosaSignIn: suspend () -> Result<Pair<String, String>> = {
        Result.failure(Exception("Not available"))
    },
    /**
     * Google sign-in, when the account website is the main sign-in. Null when
     * Google is the only sign-in (then [onSamosaSignIn] is Google).
     */
    onSamosaSignInWithGoogle: (suspend () -> Result<Pair<String, String>>)? = null,
    /** Fires when the Samosa session changed outside this screen; it re-reads it. */
    samosaSessionChanges: kotlinx.coroutines.flow.Flow<Unit> = kotlinx.coroutines.flow.emptyFlow(),
    /** Speaks a test phrase using the selected provider/draft settings and returns its real outcome. */
    onTestVoice: suspend (Language, Settings) -> VoiceTestResult = { _, _ -> VoiceTestResult.Cancelled },
    /** Android Built-in's engines and what they can do for a language; see [AndroidSpeechStatus]. */
    onCheckAndroidSpeech: suspend (AndroidSpeechQuery) -> AndroidSpeechStatus = { AndroidSpeechStatus() }
) {
    val initial = remember { load() }
    var ttsProvider by remember { mutableStateOf(initial.ttsProvider) }
    var ttsApiBaseUrl by remember { mutableStateOf(initial.ttsApiBaseUrl) }
    var ttsApiKey by remember { mutableStateOf(initial.ttsApiKey) }
    var ttsApiModel by remember { mutableStateOf(initial.ttsApiModel) }
    var ttsVoice by remember { mutableStateOf(initial.ttsVoice) }
    var podcastHostAVoice by remember { mutableStateOf(initial.podcastHostAVoice) }
    var podcastHostBVoice by remember { mutableStateOf(initial.podcastHostBVoice) }
    var sttProvider by remember { mutableStateOf(initial.sttProvider) }
    var sttApiBaseUrl by remember { mutableStateOf(initial.sttApiBaseUrl) }
    var sttApiKey by remember { mutableStateOf(initial.sttApiKey) }
    var sttApiModel by remember { mutableStateOf(initial.sttApiModel) }
    var androidTtsEngine by remember { mutableStateOf(initial.androidTtsEngine) }
    var androidTtsVoice by remember { mutableStateOf(initial.androidTtsVoice) }
    var androidSttService by remember { mutableStateOf(initial.androidSttService) }
    var androidSttOnDeviceOnly by remember { mutableStateOf(initial.androidSttOnDeviceOnly) }
    var autoReadReplies by remember { mutableStateOf(initial.autoReadReplies) }
    var autoReadVoiceReplies by remember { mutableStateOf(initial.autoReadVoiceReplies) }
    var voiceLanguage by remember { mutableStateOf(initial.voiceLanguage) }
    var sttLanguage by remember { mutableStateOf(initial.sttLanguage) }

    /** What the voice uses with the language picked here, before it is saved. */
    val resolvedVoiceLanguage = Language.fromLabel(voiceLanguage.ifBlank { initial.preferredLanguage })
    // Samosa auth state, kept live as the user signs in / out.
    var samosaToken by remember { mutableStateOf(initial.samosaSessionToken) }
    var samosaEmail by remember { mutableStateOf(initial.samosaEmail) }
    var samosaBusy by remember { mutableStateOf(false) }

    var availableTtsModels by remember { mutableStateOf<List<AudioModel>>(emptyList()) }
    var availableSttModels by remember { mutableStateOf<List<AudioModel>>(emptyList()) }
    // Null: nothing locked (no Samosa AI provider, a plan without a list, or not known yet).
    var allowedModels by remember { mutableStateOf<Set<String>?>(null) }
    val openUpsell = LocalUpsell.current
    var refreshingModels by remember { mutableStateOf(false) }
    var showTtsKey by remember { mutableStateOf(false) }
    var showSttKey by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    val localContext = LocalContext.current

    var ttsProviderExpanded by remember { mutableStateOf(false) }
    var sttProviderExpanded by remember { mutableStateOf(false) }
    var ttsModelExpanded by remember { mutableStateOf(false) }
    var ttsVoiceExpanded by remember { mutableStateOf(false) }
    var hostAVoiceExpanded by remember { mutableStateOf(false) }
    var hostBVoiceExpanded by remember { mutableStateOf(false) }
    var sttModelExpanded by remember { mutableStateOf(false) }

    val overlay = rememberSettingsOverlayState()
    val scope = rememberCoroutineScope()

    // The account, its credits and log out live on the Account screen (from
    // the drawer); this page only needs to know whether the user is signed in.
    SamosaSessionSync(
        sessionChanges = samosaSessionChanges,
        onSessionChanged = {
            val current = load()
            samosaToken = current.samosaSessionToken
            samosaEmail = current.samosaEmail
        },
        onResumed = {}
    )

    /** Runs one sign-in attempt and shows how it went. */
    fun runSamosaSignIn(startStatus: Int, signIn: suspend () -> Result<Pair<String, String>>) {
        samosaBusy = true
        status = localContext.getString(startStatus)
        scope.launch {
            val result = signIn()
            result.onSuccess { (email, token) ->
                samosaEmail = email
                samosaToken = token
                status = localContext.getString(R.string.samosa_signed_in_as, email)
            }.onFailure { e ->
                status = e.message ?: localContext.getString(R.string.samosa_sign_in_failed)
            }
            samosaBusy = false
        }
    }

    /** This page's fields, copied onto [base]. */
    fun applySpeech(base: Settings) = base.copy(
        ttsProvider = ttsProvider,
        ttsApiBaseUrl = ttsApiBaseUrl.trim(),
        ttsApiKey = ttsApiKey.trim(),
        ttsApiModel = ttsApiModel.trim(),
        ttsVoice = ttsVoice.trim(),
        podcastHostAVoice = podcastHostAVoice.trim(),
        podcastHostBVoice = podcastHostBVoice.trim(),
        sttProvider = sttProvider,
        sttApiBaseUrl = sttApiBaseUrl.trim(),
        sttApiKey = sttApiKey.trim(),
        sttApiModel = sttApiModel.trim(),
        androidTtsEngine = androidTtsEngine,
        androidTtsVoice = androidTtsVoice,
        androidSttService = androidSttService,
        androidSttOnDeviceOnly = androidSttOnDeviceOnly,
        autoReadReplies = autoReadReplies,
        autoReadVoiceReplies = autoReadVoiceReplies,
        voiceLanguage = voiceLanguage,
        sttLanguage = sttLanguage.trim()
    )

    /**
     * What storage held when this page last saved, so [dirty] compares the form
     * against it rather than reading storage on every recomposition. Starts from
     * the form's own reading of storage (trimmed, limits defaulted), so a page
     * nobody touched never counts as changed.
     */
    var baseline by remember { mutableStateOf(applySpeech(initial)) }
    val dirty = applySpeech(baseline) != baseline

    fun commit() {
        onSave { applySpeech(it) }
        baseline = applySpeech(baseline)
    }

    /** Switches and the language pickers save as they change, like every other settings switch; [baseline] follows. */
    fun saveSwitch(change: (Settings) -> Settings) {
        onSave(change)
        baseline = change(baseline)
    }

    /** As stored, plus the unsaved edits — audio-model discovery needs both. */
    fun draftSpeech(): Settings = applySpeech(load())

    fun isValidHttpUrl(value: String): Boolean = value.trim().toHttpUrlOrNull() != null

    /**
     * True when the chosen TTS/STT providers have what they need. Mirrors
     * [Settings.isSpeechConfigured] and also rejects malformed HTTP URLs.
     */
    fun speechConfigValid(): Boolean {
        val ttsOk = when (ttsProvider) {
            AudioProvider.SAMOSA_AI -> samosaToken.isNotBlank()
            AudioProvider.API -> isValidHttpUrl(ttsApiBaseUrl)
            else -> true
        }
        val sttOk = when (sttProvider) {
            AudioProvider.SAMOSA_AI -> samosaToken.isNotBlank()
            AudioProvider.API -> isValidHttpUrl(sttApiBaseUrl)
            else -> true
        }
        return ttsOk && sttOk
    }
    val guardedBack = rememberUnsavedChangesGuard(
        dirty = dirty,
        onSave = ::commit,
        onLeave = onBack,
        canSave = speechConfigValid()
    )

    val refreshAudioModelsAction = {
        if (!refreshingModels) {
            refreshingModels = true
            statusIsError = false
            status = localContext.getString(R.string.speech_refreshing_audio_models)
            scope.launch {
                try {
                    val result = onRefreshAudioModels(draftSpeech())
                    if (result.ttsError == null) availableTtsModels = result.ttsModels
                    if (result.sttError == null) availableSttModels = result.sttModels
                    val tts = result.ttsModels
                    val stt = result.sttModels
                    val strings = localContext.stringLookup()
                    val initialStatus = formatAudioModelRefreshStatus(
                        ttsError = result.ttsError,
                        sttError = result.sttError,
                        ttsCount = tts.size,
                        sttCount = stt.size,
                        replacementNotices = emptyList(),
                        strings = strings
                    )
                    status = initialStatus.first
                    statusIsError = initialStatus.second
                    val samosa = ttsProvider == AudioProvider.SAMOSA_AI || sttProvider == AudioProvider.SAMOSA_AI
                    allowedModels = if (samosa) {
                        try {
                            onFetchAllowedModels()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            allowedModels
                        }
                    } else {
                        null
                    }
                    // A chosen Samosa AI model outside the plan would be refused on
                    // every use: switch to one the plan allows before it is saved.
                    fun replacement(current: String, models: List<AudioModel>): String? =
                        if (ModelAccess.isLocked(current, allowedModels)) {
                            models.firstOrNull { !ModelAccess.isLocked(it.id, allowedModels) }?.id
                        } else {
                            null
                        }
                    val replacementNotices = mutableListOf<String>()
                    if (ttsProvider == AudioProvider.SAMOSA_AI && result.ttsError == null) {
                        replacement(ttsApiModel, tts)?.let {
                            replacementNotices += localContext.getString(R.string.ai_config_model_not_in_plan, ttsApiModel, it)
                            ttsApiModel = it
                        }
                    }
                    if (sttProvider == AudioProvider.SAMOSA_AI && result.sttError == null) {
                        replacement(sttApiModel, stt)?.let {
                            replacementNotices += localContext.getString(R.string.ai_config_model_not_in_plan, sttApiModel, it)
                            sttApiModel = it
                        }
                    }
                    if (replacementNotices.isNotEmpty()) {
                        val finalStatus = formatAudioModelRefreshStatus(
                            ttsError = result.ttsError,
                            sttError = result.sttError,
                            ttsCount = tts.size,
                            sttCount = stt.size,
                            replacementNotices = replacementNotices,
                            strings = strings
                        )
                        status = finalStatus.first
                        statusIsError = finalStatus.second
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    statusIsError = true
                    status = localContext.getString(
                        R.string.speech_models_refresh_failed,
                        e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                    )
                } finally {
                    refreshingModels = false
                }
            }
        }
    }

    LaunchedEffect(ttsProvider, sttProvider) {
        if (ttsProvider == AudioProvider.API || ttsProvider == AudioProvider.SAMOSA_AI ||
            sttProvider == AudioProvider.API || sttProvider == AudioProvider.SAMOSA_AI
        ) {
            refreshAudioModelsAction()
        }
    }

    // Asked only once Android Built-in is picked, since probing binds the phone's
    // engines, and again on every return, which may be from changing them.
    var androidSpeech by remember { mutableStateOf(AndroidSpeechStatus()) }
    var resumes by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumes++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val usesAndroidSpeech = ttsProvider == AudioProvider.ANDROID || sttProvider == AudioProvider.ANDROID
    LaunchedEffect(
        usesAndroidSpeech,
        androidTtsEngine,
        androidSttService,
        androidSttOnDeviceOnly,
        resolvedVoiceLanguage,
        resumes
    ) {
        if (usesAndroidSpeech) {
            androidSpeech = onCheckAndroidSpeech(
                AndroidSpeechQuery(
                    resolvedVoiceLanguage,
                    androidTtsEngine,
                    androidSttService,
                    androidSttOnDeviceOnly
                )
            )
        }
    }

    SettingsScaffold(title = stringResource(SettingsPage.SPEECH.title), onBack = guardedBack, overlay = overlay) {
        // ---- Voice / speech recommendations ----
        Text(
            stringResource(R.string.speech_for_mixed_language_text_like),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        val samosaAudioSelected = ttsProvider == AudioProvider.SAMOSA_AI ||
            sttProvider == AudioProvider.SAMOSA_AI
        if (samosaAudioSelected) {
            SamosaAuthSection(
                email = samosaEmail,
                signedIn = samosaToken.isNotBlank(),
                busy = samosaBusy,
                modelsOnly = true,
                onSignIn = {
                    runSamosaSignIn(
                        // In the F-Droid build the website is the sign-in but the
                        // Google callback is null (see SettingsCommon): say so.
                        if (onSamosaSignInWithGoogle != null || Channel.isFdroid) {
                            R.string.samosa_opening_sign_in
                        } else {
                            R.string.samosa_signing_in_google
                        },
                        onSamosaSignIn
                    )
                },
                onSignInWithGoogle = onSamosaSignInWithGoogle?.let { google ->
                    {
                        runSamosaSignIn(R.string.samosa_signing_in_google, google)
                    }
                }
            )
        }
        ExposedDropdownMenuBox(
            expanded = ttsProviderExpanded,
            onExpandedChange = { ttsProviderExpanded = it }
        ) {
            OutlinedTextField(
                value = stringResource(ttsProvider.nameRes),
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.speech_tts_provider)) },
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(
                        expanded = ttsProviderExpanded
                    )
                },
                modifier = Modifier.fillMaxWidth().menuAnchor().settingsField("settings_tts_provider")
            )
            SkinExposedDropdownMenu(
                expanded = ttsProviderExpanded,
                onDismissRequest = { ttsProviderExpanded = false }
            ) {
                AudioProvider.entries.forEach { provider ->
                    DropdownMenuItem(
                        text = { Text(stringResource(provider.nameRes)) },
                        onClick = {
                            ttsProvider = provider
                            ttsProviderExpanded = false
                        }
                    )
                }
            }
        }
        when (ttsProvider) {
            AudioProvider.SAMOSA_AI -> {
                TtsModelPicker(
                    selectedModel = ttsApiModel,
                    availableModels = availableTtsModels,
                    refreshing = refreshingModels,
                    expanded = ttsModelExpanded,
                    onExpandedChange = { ttsModelExpanded = it },
                    onRefresh = refreshAudioModelsAction,
                    onSelect = {
                        ttsApiModel = it
                        ttsModelExpanded = false
                    },
                    isLocked = { ModelAccess.isLocked(it, allowedModels) },
                    onLocked = {
                        ttsModelExpanded = false
                        openUpsell(UpsellReason.GENERAL)
                    }
                )
                TtsVoicePicker(
                    selectedModel = ttsApiModel,
                    selectedVoice = ttsVoice,
                    availableModels = availableTtsModels,
                    expanded = ttsVoiceExpanded,
                    onExpandedChange = { ttsVoiceExpanded = it },
                    onSelect = {
                        ttsVoice = it
                        ttsVoiceExpanded = false
                    },
                    onClearVoice = { ttsVoice = "" }
                )
                SpeechDocsLink(modifier = Modifier.testTag("settings_tts_docs_link"))
            }
            AudioProvider.API -> {
                OutlinedTextField(
                    value = ttsApiBaseUrl,
                    onValueChange = { ttsApiBaseUrl = it },
                    label = { Text(stringResource(R.string.speech_tts_api_base_url)) },
                    singleLine = true,
                    isError = ttsApiBaseUrl.isNotBlank() && !isValidHttpUrl(ttsApiBaseUrl),
                    supportingText = if (ttsApiBaseUrl.isNotBlank() && !isValidHttpUrl(ttsApiBaseUrl)) {
                        { Text(stringResource(R.string.speech_api_url_invalid)) }
                    } else {
                        null
                    },
                    placeholder = { Text("http://${BuildConfig.DEV_LAN_HOST}:8969/v1") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = ttsApiKey,
                    onValueChange = { ttsApiKey = it },
                    label = { Text(stringResource(R.string.speech_tts_api_key_optional)) },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.speech_leave_blank_to_use_main)) },
                    visualTransformation = if (showTtsKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        TextButton(onClick = { showTtsKey = !showTtsKey }) {
                            Text(stringResource(if (showTtsKey) R.string.speech_hide else R.string.speech_show))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                TtsModelPicker(
                    selectedModel = ttsApiModel,
                    availableModels = availableTtsModels,
                    refreshing = refreshingModels,
                    expanded = ttsModelExpanded,
                    onExpandedChange = { ttsModelExpanded = it },
                    onRefresh = refreshAudioModelsAction,
                    onSelect = {
                        ttsApiModel = it
                        ttsModelExpanded = false
                    }
                )
                TtsVoicePicker(
                    selectedModel = ttsApiModel,
                    selectedVoice = ttsVoice,
                    availableModels = availableTtsModels,
                    expanded = ttsVoiceExpanded,
                    onExpandedChange = { ttsVoiceExpanded = it },
                    onSelect = {
                        ttsVoice = it
                        ttsVoiceExpanded = false
                    },
                    onClearVoice = { ttsVoice = "" }
                )
            }
            AudioProvider.ANDROID -> AndroidTtsSettings(
                status = androidSpeech,
                language = resolvedVoiceLanguage,
                engine = androidTtsEngine,
                onEngine = {
                    // Voices belong to an engine; the new one starts on its own choice.
                    if (it != androidTtsEngine) androidTtsVoice = ""
                    androidTtsEngine = it
                },
                voice = androidTtsVoice,
                onVoice = { androidTtsVoice = it }
            )
            AudioProvider.NONE -> Unit
        }
        // ---- Podcast hosts (synthesize_podcast_dialogue) ----
        // Advanced: only two-host podcast generation reads these, and the
        // defaults (the TTS voice for host A, an automatically chosen second
        // voice for host B) already work.
        if (ttsProvider.isApiBased()) {
            SettingsAdvancedSection(testTag = "settings_speech_advanced") {
                Text(
                    stringResource(R.string.speech_podcast_hosts_the_two_voices),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TtsVoicePicker(
                    selectedModel = ttsApiModel,
                    selectedVoice = podcastHostAVoice,
                    availableModels = availableTtsModels,
                    expanded = hostAVoiceExpanded,
                    onExpandedChange = { hostAVoiceExpanded = it },
                    onSelect = {
                        podcastHostAVoice = it
                        hostAVoiceExpanded = false
                    },
                    onClearVoice = { podcastHostAVoice = "" },
                    label = stringResource(R.string.speech_podcast_host_a_voice_optional)
                )
                TtsVoicePicker(
                    selectedModel = ttsApiModel,
                    selectedVoice = podcastHostBVoice,
                    availableModels = availableTtsModels,
                    expanded = hostBVoiceExpanded,
                    onExpandedChange = { hostBVoiceExpanded = it },
                    onSelect = {
                        podcastHostBVoice = it
                        hostBVoiceExpanded = false
                    },
                    onClearVoice = { podcastHostBVoice = "" },
                    label = stringResource(R.string.speech_podcast_host_b_voice_optional)
                )
            }
        }
        ExposedDropdownMenuBox(
            expanded = sttProviderExpanded,
            onExpandedChange = { sttProviderExpanded = it }
        ) {
            OutlinedTextField(
                value = stringResource(sttProvider.nameRes),
                onValueChange = {},
                readOnly = true,
                label = { Text(stringResource(R.string.speech_stt_provider)) },
                trailingIcon = {
                    ExposedDropdownMenuDefaults.TrailingIcon(
                        expanded = sttProviderExpanded
                    )
                },
                modifier = Modifier.fillMaxWidth().menuAnchor().settingsField("settings_stt_provider")
            )
            SkinExposedDropdownMenu(
                expanded = sttProviderExpanded,
                onDismissRequest = { sttProviderExpanded = false }
            ) {
                AudioProvider.entries.forEach { provider ->
                    DropdownMenuItem(
                        text = { Text(stringResource(provider.nameRes)) },
                        onClick = {
                            sttProvider = provider
                            sttProviderExpanded = false
                        }
                    )
                }
            }
        }
        when (sttProvider) {
            AudioProvider.SAMOSA_AI -> {
                SttModelPicker(
                    selectedModel = sttApiModel,
                    availableModels = availableSttModels,
                    refreshing = refreshingModels,
                    expanded = sttModelExpanded,
                    onExpandedChange = { sttModelExpanded = it },
                    onRefresh = refreshAudioModelsAction,
                    onSelect = {
                        sttApiModel = it
                        sttModelExpanded = false
                    },
                    isLocked = { ModelAccess.isLocked(it, allowedModels) },
                    onLocked = {
                        sttModelExpanded = false
                        openUpsell(UpsellReason.GENERAL)
                    }
                )
                SpeechDocsLink(modifier = Modifier.testTag("settings_stt_docs_link"))
            }
            AudioProvider.API -> {
                OutlinedTextField(
                    value = sttApiBaseUrl,
                    onValueChange = { sttApiBaseUrl = it },
                    label = { Text(stringResource(R.string.speech_stt_api_base_url)) },
                    singleLine = true,
                    isError = sttApiBaseUrl.isNotBlank() && !isValidHttpUrl(sttApiBaseUrl),
                    supportingText = if (sttApiBaseUrl.isNotBlank() && !isValidHttpUrl(sttApiBaseUrl)) {
                        { Text(stringResource(R.string.speech_api_url_invalid)) }
                    } else {
                        null
                    },
                    placeholder = { Text("http://${BuildConfig.DEV_LAN_HOST}:8969/v1") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sttApiKey,
                    onValueChange = { sttApiKey = it },
                    label = { Text(stringResource(R.string.speech_stt_api_key_optional)) },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.speech_leave_blank_to_use_main)) },
                    visualTransformation = if (showSttKey) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    trailingIcon = {
                        TextButton(onClick = { showSttKey = !showSttKey }) {
                            Text(stringResource(if (showSttKey) R.string.speech_hide else R.string.speech_show))
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                SttModelPicker(
                    selectedModel = sttApiModel,
                    availableModels = availableSttModels,
                    refreshing = refreshingModels,
                    expanded = sttModelExpanded,
                    onExpandedChange = { sttModelExpanded = it },
                    onRefresh = refreshAudioModelsAction,
                    onSelect = {
                        sttApiModel = it
                        sttModelExpanded = false
                    }
                )
            }
            AudioProvider.ANDROID -> AndroidSttSettings(
                status = androidSpeech,
                language = resolvedVoiceLanguage,
                service = androidSttService,
                onService = { androidSttService = it },
                onDeviceOnly = androidSttOnDeviceOnly,
                onOnDeviceOnly = { on ->
                    androidSttOnDeviceOnly = on
                    saveSwitch { it.copy(androidSttOnDeviceOnly = on) }
                }
            )
            AudioProvider.NONE -> Unit
        }
        HorizontalDivider(thickness = 1.dp)
        VoiceLanguageSection(
            voiceLanguage = voiceLanguage,
            // Pickers save as they change, like the switches: their Save button
            // waits on the provider setup, which a language has nothing to do with.
            onVoiceLanguage = { lang ->
                voiceLanguage = lang
                saveSwitch { it.copy(voiceLanguage = lang) }
            },
            replyLanguage = initial.preferredLanguage,
            sttLanguage = sttLanguage,
            onSttLanguage = { lang ->
                sttLanguage = lang
                saveSwitch { it.copy(sttLanguage = lang.trim()) }
            },
            sttProvider = sttProvider,
            sttModel = sttApiModel,
            sttModels = availableSttModels,
            onTestVoice = { lang -> onTestVoice(lang, draftSpeech()) },
            ttsProvider = ttsProvider
        )
        // Android Built-in's problems are shown by its own availability lines above.
        SpeechLanguageWarnings(
            listOfNotNull(
                SpeechLanguageCheck.ttsWarning(
                    ttsProvider,
                    ttsApiModel,
                    ttsVoice,
                    availableTtsModels,
                    resolvedVoiceLanguage,
                    LocalContext.current.stringLookup()
                )
            ) + SpeechLanguageCheck.sttWarnings(
                sttProvider,
                sttApiModel,
                sttLanguage,
                availableSttModels,
                resolvedVoiceLanguage,
                LocalContext.current.stringLookup()
            )
        )
        SettingsToggleRow(
            label = stringResource(R.string.speech_auto_read_replies_aloud),
            checked = autoReadReplies,
            onCheckedChange = { on ->
                autoReadReplies = on
                saveSwitch { it.copy(autoReadReplies = on) }
            },
            isLarge = true,
            switchTestTag = "settings_auto_read_replies"
        )
        // Moot while every reply is read aloud anyway.
        SettingsToggleRow(
            label = stringResource(R.string.speech_auto_read_voice_replies),
            checked = autoReadVoiceReplies || autoReadReplies,
            onCheckedChange = { on ->
                autoReadVoiceReplies = on
                saveSwitch { it.copy(autoReadVoiceReplies = on) }
            },
            isLarge = true,
            enabled = !autoReadReplies,
            switchTestTag = "settings_auto_read_voice_replies"
        )
        Button(
            onClick = {
                commit()
                overlay.show(localContext.getString(R.string.settings_saved))
                status = null
                statusIsError = false
            },
            enabled = speechConfigValid(),
            modifier = Modifier.fillMaxWidth().testTag("settings_save_speech")
        ) { Text(stringResource(R.string.speech_save_speech_settings)) }
        if (ttsProvider.isApiBased() && ttsApiModel.isBlank()) {
            Text(
                stringResource(R.string.speech_api_model_missing),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        status?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = if (statusIsError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }
    }
}

/** TTS model picker dropdown — shared by Samosa AI and External API sections. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsModelPicker(
    selectedModel: String,
    availableModels: List<AudioModel>,
    refreshing: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    /** Models outside the user's Samosa AI plan: shown with a lock, opening [onLocked]. */
    isLocked: (String) -> Boolean = { false },
    onLocked: () -> Unit = {}
) {
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = {
            onExpandedChange(it)
            if (it) onRefresh()
        }
    ) {
        OutlinedTextField(
            value = selectedModel.ifEmpty { stringResource(R.string.speech_select_model) },
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.speech_tts_model)) },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            modifier = Modifier.fillMaxWidth().menuAnchor()
        )
        SkinExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (refreshing) R.string.speech_refreshing else R.string.speech_refresh_audio_models
                        )
                    )
                },
                onClick = onRefresh
            )
            if (availableModels.isEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.speech_no_models_found)) },
                    onClick = { onExpandedChange(false) }
                )
            } else {
                availableModels.forEach { audioModel ->
                    ModelMenuItem(
                        model = audioModel.id,
                        locked = isLocked(audioModel.id),
                        onPick = { onSelect(audioModel.id) },
                        onLocked = onLocked
                    )
                }
            }
        }
    }
}

/** TTS voice picker — always renders a hybrid text+dropdown like [SttLanguagePicker].
 *  Two-tier voice list:
 *  1. The selected model's own [AudioModel.voices] (Kokoro names like `af_heart`,
 *     `am_adam`, … that the server guarantees).
 *  2. If the selected model has no voices (or no model matches [selectedModel]),
 *     fall back to the union of every TTS model's voices in [availableModels] —
 *     covers stale saved ids and provider switches.
 *
 *  No fabricated fallback. If [availableModels] carries no voices at all, the
 *  dropdown still opens but only contains a single disabled hint item telling the
 *  user to type. The [OutlinedTextField] is editable, so the user can always type
 *  any voice ID, regardless of what (or nothing) the server returned. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TtsVoicePicker(
    selectedModel: String,
    selectedVoice: String,
    availableModels: List<AudioModel>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onSelect: (String) -> Unit,
    onClearVoice: () -> Unit,
    label: String = stringResource(R.string.speech_tts_voice_optional)
) {
    val selectedModelObj = availableModels.firstOrNull { it.id == selectedModel }
    val voicesList: List<VoiceInfo> = run {
        val fromSelected = selectedModelObj?.voices.orEmpty()
        if (fromSelected.isNotEmpty()) {
            fromSelected
        } else {
            availableModels.flatMap { it.voices }
        }
    }
    val hasAnyVoices = voicesList.isNotEmpty()
    val defaultVoiceLabel = selectedModelObj?.defaultVoice
        ?: voicesList.firstOrNull()?.id
        ?: stringResource(R.string.speech_provider_default_voice)
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = onExpandedChange
    ) {
        OutlinedTextField(
            value = selectedVoice,
            onValueChange = onSelect,
            label = { Text(label) },
            placeholder = {
                if (hasAnyVoices) {
                    Text(stringResource(R.string.speech_default_voice_or_pick, defaultVoiceLabel))
                } else {
                    Text(stringResource(R.string.speech_type_a_voice_id_picker))
                }
            },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            modifier = Modifier.fillMaxWidth().menuAnchor()
        )
        SkinExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.speech_default_clear)) },
                onClick = onClearVoice
            )
            if (hasAnyVoices) {
                voicesList.forEach { voiceInfo ->
                    DropdownMenuItem(
                        text = { Text(voiceInfo.displayLabel) },
                        onClick = { onSelect(voiceInfo.id) }
                    )
                }
            } else {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.speech_no_voices_suggested_type_a)) },
                    onClick = { },
                    enabled = false
                )
            }
        }
    }
}

/** STT model picker dropdown — shared by Samosa AI and External API sections. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SttModelPicker(
    selectedModel: String,
    availableModels: List<AudioModel>,
    refreshing: Boolean,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onSelect: (String) -> Unit,
    /** Models outside the user's Samosa AI plan: shown with a lock, opening [onLocked]. */
    isLocked: (String) -> Boolean = { false },
    onLocked: () -> Unit = {}
) {
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = {
            onExpandedChange(it)
            if (it) onRefresh()
        }
    ) {
        OutlinedTextField(
            value = selectedModel.ifEmpty { stringResource(R.string.speech_select_model) },
            onValueChange = {},
            readOnly = true,
            label = { Text(stringResource(R.string.speech_stt_model)) },
            trailingIcon = {
                ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded)
            },
            modifier = Modifier.fillMaxWidth().menuAnchor()
        )
        SkinExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { onExpandedChange(false) }
        ) {
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(
                            if (refreshing) R.string.speech_refreshing else R.string.speech_refresh_audio_models
                        )
                    )
                },
                onClick = onRefresh
            )
            if (availableModels.isEmpty()) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.speech_no_models_found)) },
                    onClick = { onExpandedChange(false) }
                )
            } else {
                availableModels.forEach { audioModel ->
                    ModelMenuItem(
                        model = audioModel.id,
                        locked = isLocked(audioModel.id),
                        onPick = { onSelect(audioModel.id) },
                        onLocked = onLocked
                    )
                }
            }
        }
    }
}

/** Inline link to the Samosa AI docs on choosing a voice and language. */
@Composable
private fun SpeechDocsLink(modifier: Modifier = Modifier) {
    val uriHandler = LocalUriHandler.current
    val context = LocalContext.current
    Text(
        text = stringResource(R.string.speech_how_to_choose_a_voice),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        textDecoration = TextDecoration.Underline,
        modifier = modifier
            .fillMaxWidth()
            .clickable {
                try {
                    uriHandler.openUri(AudioLanguageLabels.SPEECH_DOCS_URL)
                } catch (_: Exception) {
                    Toast.makeText(context, context.getString(R.string.speech_no_app_can_open_the), Toast.LENGTH_SHORT)
                        .show()
                }
            }
    )
}

/**
 * Formats the model-refresh status line while ensuring TTS/STT errors are never
 * overwritten or cleared by a successful counterpart or model-replacement notice.
 */
internal fun formatAudioModelRefreshStatus(
    ttsError: String?,
    sttError: String?,
    ttsCount: Int,
    sttCount: Int,
    replacementNotices: List<String>,
    strings: StringLookup
): Pair<String, Boolean> {
    val errors = buildList {
        ttsError?.let { add(strings(R.string.speech_models_tts_refresh_failed, it)) }
        sttError?.let { add(strings(R.string.speech_models_stt_refresh_failed, it)) }
    }
    return when {
        errors.isNotEmpty() -> {
            val base = strings(R.string.speech_models_refresh_failed, errors.joinToString(" · "))
            (listOf(base) + replacementNotices).joinToString(" · ") to true
        }
        replacementNotices.isNotEmpty() -> replacementNotices.joinToString(" · ") to false
        else -> strings(R.string.speech_models_found, ttsCount, sttCount) to false
    }
}

/** The provider's name in the display language; [AudioProvider.label] is the English one tools report. */
@get:StringRes
internal val AudioProvider.nameRes: Int
    get() = when (this) {
        AudioProvider.ANDROID -> R.string.audio_provider_android
        AudioProvider.SAMOSA_AI -> R.string.audio_provider_samosa
        AudioProvider.API -> R.string.audio_provider_api
        AudioProvider.NONE -> R.string.audio_provider_none
    }
