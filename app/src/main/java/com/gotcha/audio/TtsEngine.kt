package com.gotcha.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.gotcha.R
import com.gotcha.i18n.Language
import com.gotcha.i18n.StringLookup
import com.gotcha.i18n.stringLookup
import com.gotcha.ui.nameRes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicLong

/** Override config for one API TTS request (e.g. testing unsaved Settings drafts without mutating state). */
internal data class TtsApiOverride(
    val provider: AudioProvider,
    val baseUrl: String,
    val apiKey: String
)

/** Active request token so stop/preemption cancels the owning HTTP call/playback and blocks stale completions. */
internal class ActiveTtsRequest(val id: Long) {
    @Volatile
    var cancelled: Boolean = false
        private set

    @Volatile
    private var cancelHook: (() -> Unit)? = null

    fun setCancelHook(hook: (() -> Unit)?) {
        val runNow: Boolean
        synchronized(this) {
            cancelHook = hook
            runNow = cancelled && hook != null
        }
        if (runNow) runCatching { hook?.invoke() }
    }

    fun cancel() {
        val hook: (() -> Unit)?
        synchronized(this) {
            cancelled = true
            hook = cancelHook
            cancelHook = null
        }
        runCatching { hook?.invoke() }
    }

    /** Stops the owning backend hook (e.g. on timeout) without marking the request caller-cancelled. */
    fun stopBackendHook() {
        val hook: (() -> Unit)?
        synchronized(this) {
            hook = cancelHook
            cancelHook = null
        }
        runCatching { hook?.invoke() }
    }
}

/** Injectable playback seam so unit tests can verify focus/write/timeout/release handling deterministically. */
internal interface TtsAudioPlayer {
    suspend fun play(
        audio: ParsedPcmAudio,
        request: ActiveTtsRequest,
        strings: StringLookup,
        timeoutSlackMs: Long
    ): TtsResult

    fun stopCurrent()
}

/** Thin wrapper around a static-mode [AudioTrack] so tests can exercise the real player state machine. */
internal interface StaticAudioTrackHandle {
    val state: Int
    fun setNotificationMarkerPosition(markerInFrames: Int): Int
    fun setPlaybackPositionUpdateListener(listener: AudioTrack.OnPlaybackPositionUpdateListener?)
    fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int
    fun play()
    fun pause()
    fun flush()
    fun release()
}

private class RealStaticAudioTrackHandle(private val track: AudioTrack) : StaticAudioTrackHandle {
    override val state: Int get() = track.state
    override fun setNotificationMarkerPosition(markerInFrames: Int): Int =
        track.setNotificationMarkerPosition(markerInFrames)
    override fun setPlaybackPositionUpdateListener(listener: AudioTrack.OnPlaybackPositionUpdateListener?) =
        track.setPlaybackPositionUpdateListener(listener)
    override fun write(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int =
        track.write(audioData, offsetInBytes, sizeInBytes)
    override fun play() = track.play()
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun release() = track.release()
}

/** MODE_STATIC tracks legitimately report [AudioTrack.STATE_NO_STATIC_DATA] until the first successful write. */
internal fun isStaticTrackInitialState(state: Int): Boolean =
    state == AudioTrack.STATE_INITIALIZED || state == AudioTrack.STATE_NO_STATIC_DATA

internal class AndroidTtsAudioPlayer(
    private val context: Context,
    private val requestLock: Any = Any(),
    private val isRequestOwned: (ActiveTtsRequest) -> Boolean = { !it.cancelled }
) : TtsAudioPlayer {
    @Volatile
    private var currentTrack: StaticAudioTrackHandle? = null

    @Volatile
    private var currentRequestId: Long? = null

    @Volatile
    private var playbackGate: CompletableDeferred<TtsResult>? = null

    internal var minBufferSizeProvider: (sampleRateHz: Int, channelMask: Int, encoding: Int) -> Int =
        AudioTrack::getMinBufferSize

    internal var staticTrackFactory: (
        attrs: AudioAttributes,
        format: AudioFormat,
        bufferBytes: Int
    ) -> StaticAudioTrackHandle = { attrs, format, bufferBytes ->
        RealStaticAudioTrackHandle(
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferBytes)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        )
    }

    @Suppress("ReturnCount")
    override suspend fun play(
        audio: ParsedPcmAudio,
        request: ActiveTtsRequest,
        strings: StringLookup,
        timeoutSlackMs: Long
    ): TtsResult {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val focusRequest = requestFocus(audioManager, attrs)
        if (focusRequest == FOCUS_FAILED) {
            return TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.PLAYBACK,
                    strings,
                    detail = "audio focus denied",
                    messageOverride = strings(R.string.tts_error_audio_focus)
                )
            )
        }

        var track: StaticAudioTrackHandle? = null
        val done = CompletableDeferred<TtsResult>()
        var outcome: TtsResult = TtsResult.Cancelled
        try {
            if (!isRequestOwned(request)) return TtsResult.Cancelled
            val built = createStaticTrack(audio, attrs, strings)
            when (built) {
                is StaticTrackCreation.Failed -> return built.result
                is StaticTrackCreation.Ready -> track = built.track
            }
            val earlyResult = startStaticTrack(track, audio, request, strings, done)
            if (earlyResult != null) return earlyResult
            outcome = awaitStaticTrackPlayback(audio, request, strings, done, timeoutSlackMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            outcome = TtsResult.Failure(TtsFailures.of(TtsFailureType.PERMISSION, strings, detail = e.message))
        } catch (e: Exception) {
            outcome = if (request.cancelled) {
                TtsResult.Cancelled
            } else {
                TtsResult.Failure(TtsFailures.of(TtsFailureType.PLAYBACK, strings, detail = e.message))
            }
        } finally {
            request.setCancelHook(null)
            val releaseError = releaseTrack(track, request.id)
            abandonFocus(audioManager, focusRequest)
            outcome = applyTrackReleaseOutcome(releaseError, request, outcome, strings)
        }
        return outcome
    }

    private sealed interface StaticTrackCreation {
        data class Ready(val track: StaticAudioTrackHandle) : StaticTrackCreation
        data class Failed(val result: TtsResult) : StaticTrackCreation
    }

    private fun createStaticTrack(
        audio: ParsedPcmAudio,
        attrs: AudioAttributes,
        strings: StringLookup
    ): StaticTrackCreation {
        val channelMask = if (audio.channelCount == 2) {
            AudioFormat.CHANNEL_OUT_STEREO
        } else {
            AudioFormat.CHANNEL_OUT_MONO
        }
        val minBuffer = minBufferSizeProvider(
            audio.sampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer == AudioTrack.ERROR_BAD_VALUE || minBuffer == AudioTrack.ERROR) {
            return StaticTrackCreation.Failed(
                TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.INVALID_AUDIO,
                        strings,
                        detail = "getMinBufferSize=$minBuffer",
                        messageOverride = strings(R.string.tts_error_audio_unsupported)
                    )
                )
            )
        }
        val bufferBytes = maxOf(audio.pcmData.size, minBuffer)
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(audio.sampleRateHz)
            .setChannelMask(channelMask)
            .build()
        return StaticTrackCreation.Ready(staticTrackFactory(attrs, format, bufferBytes))
    }

    private fun startStaticTrack(
        built: StaticAudioTrackHandle,
        audio: ParsedPcmAudio,
        request: ActiveTtsRequest,
        strings: StringLookup,
        done: CompletableDeferred<TtsResult>
    ): TtsResult? {
        // MODE_STATIC reports STATE_NO_STATIC_DATA until the first successful write().
        if (!isStaticTrackInitialState(built.state)) {
            return TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.PLAYBACK,
                    strings,
                    detail = "AudioTrack initial state=${built.state}"
                )
            )
        }
        val registered = synchronized(requestLock) {
            if (!isRequestOwned(request)) {
                false
            } else {
                currentTrack = built
                currentRequestId = request.id
                playbackGate = done
                request.setCancelHook {
                    runCatching {
                        built.pause()
                        built.flush()
                    }
                    done.complete(TtsResult.Cancelled)
                }
                true
            }
        }
        if (!registered) return TtsResult.Cancelled
        val writeFailure = writeStaticTrackData(built, audio, request, strings)
        if (writeFailure != null) return writeFailure
        built.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
            override fun onMarkerReached(t: AudioTrack?) {
                done.complete(TtsResult.Success())
            }
            override fun onPeriodicNotification(t: AudioTrack?) {}
        })
        val started = synchronized(requestLock) {
            if (!isRequestOwned(request)) {
                false
            } else {
                built.play()
                true
            }
        }
        return if (started) null else TtsResult.Cancelled
    }

    private fun writeStaticTrackData(
        built: StaticAudioTrackHandle,
        audio: ParsedPcmAudio,
        request: ActiveTtsRequest,
        strings: StringLookup
    ): TtsResult? {
        val written = built.write(audio.pcmData, 0, audio.pcmData.size)
        if (!isRequestOwned(request)) return TtsResult.Cancelled
        val errorDetail = when {
            written < 0 -> "AudioTrack.write=$written"
            written < audio.pcmData.size -> "AudioTrack short write ($written/${audio.pcmData.size})"
            built.state != AudioTrack.STATE_INITIALIZED -> "AudioTrack post-write state=${built.state}"
            else -> {
                val markerStatus = built.setNotificationMarkerPosition(audio.frameCount)
                if (markerStatus != AudioTrack.SUCCESS) "setNotificationMarkerPosition=$markerStatus" else null
            }
        }
        return errorDetail?.let { detail ->
            TtsResult.Failure(TtsFailures.of(TtsFailureType.PLAYBACK, strings, detail = detail))
        }
    }

    private suspend fun awaitStaticTrackPlayback(
        audio: ParsedPcmAudio,
        request: ActiveTtsRequest,
        strings: StringLookup,
        done: CompletableDeferred<TtsResult>,
        timeoutSlackMs: Long
    ): TtsResult = withTimeoutOrNull(audio.durationMs + timeoutSlackMs) {
        done.await()
    } ?: if (request.cancelled) {
        TtsResult.Cancelled
    } else {
        TtsResult.Failure(
            TtsFailures.of(
                TtsFailureType.TIMEOUT,
                strings,
                detail = "playback marker timeout (${audio.durationMs}ms)",
                messageOverride = strings(R.string.tts_error_callback_timeout)
            )
        )
    }

    private fun applyTrackReleaseOutcome(
        releaseError: Throwable?,
        request: ActiveTtsRequest,
        outcome: TtsResult,
        strings: StringLookup
    ): TtsResult {
        if (releaseError == null || request.cancelled) return outcome
        try {
            Log.w("TtsEngine", "AudioTrack release failed", releaseError)
        } catch (_: Throwable) {
        }
        return if (outcome is TtsResult.Success) {
            TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.PLAYBACK,
                    strings,
                    detail = "release failed: ${releaseError.message}"
                )
            )
        } else {
            outcome
        }
    }

    override fun stopCurrent() {
        val track: StaticAudioTrackHandle?
        val gate: CompletableDeferred<TtsResult>?
        synchronized(requestLock) {
            track = currentTrack
            gate = playbackGate
        }
        try {
            track?.pause()
            track?.flush()
        } catch (_: Exception) {
        }
        gate?.complete(TtsResult.Cancelled)
    }

    private fun releaseTrack(track: StaticAudioTrackHandle?, requestId: Long): Exception? {
        val target = track ?: return null
        val err = try {
            target.release()
            null
        } catch (e: Exception) {
            e
        }
        synchronized(requestLock) {
            if (currentTrack === target && currentRequestId == requestId) {
                currentTrack = null
                currentRequestId = null
                playbackGate = null
            }
        }
        return err
    }

    private fun requestFocus(audioManager: AudioManager?, attrs: AudioAttributes): Any? {
        if (audioManager == null) return null
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .build()
                val res = audioManager.requestAudioFocus(req)
                if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) FOCUS_FAILED else req
            } else {
                @Suppress("DEPRECATION")
                val res = audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                if (res == AudioManager.AUDIOFOCUS_REQUEST_FAILED) FOCUS_FAILED else LEGACY_FOCUS
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun abandonFocus(audioManager: AudioManager?, token: Any?) {
        if (audioManager == null || token == null || token === FOCUS_FAILED) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && token is AudioFocusRequest) {
                audioManager.abandonAudioFocusRequest(token)
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        }
    }

    private companion object {
        val FOCUS_FAILED = Any()
        val LEGACY_FOCUS = Any()
    }
}

/**
 * Text-to-Speech engine supporting two providers:
 * - Android built-in (TextToSpeech API)
 * - API-based (OpenAI-compatible /v1/audio/speech)
 */
@Suppress("TooManyFunctions", "LargeClass")
class TtsEngine(
    private val context: Context,
    apiBaseUrl: String = "",
    apiKey: String = "",
    private val onUnauthorized: (() -> Unit)? = null
) {
    private var configuredBaseUrl: String = apiBaseUrl.trim()
    private var configuredApiKey: String = apiKey
    private var configuredApiProvider: AudioProvider = AudioProvider.API

    /** Overall OkHttp call deadline for speech requests (initialized before building [audioApi]). */
    internal var speechCallTimeoutSeconds: Long = AudioApi.DEFAULT_SPEECH_CALL_TIMEOUT_SECONDS

    internal var audioApi: AudioApi? = buildAudioApi(configuredBaseUrl, configuredApiKey)
        private set

    private var androidTts: TextToSpeech? = null

    @Volatile
    private var androidReady = false

    @Volatile
    private var ttsInitGate = CompletableDeferred<Int>()

    @Volatile
    private var lastInitError: String? = null

    /** The engine [androidTts] was bound to ask for; blank = the phone's preferred one. */
    private var androidEngine = ""

    /**
     * Per-language fallback engines (issue #153): when the requested engine
     * has no voice for a language but another installed one does — Samsung
     * with no Arabic beside Google with it, say — the winner is remembered so
     * later speaks go straight there. Cleared with a new engine choice, so an
     * explicit pick always wins again.
     */
    private var requestedEngine = ""
    private val fallbackEngines = mutableMapOf<Language, String>()

    private val _isSpeaking = MutableStateFlow(false)

    /** True while [speak] / [speakResult] is synthesizing or playing audio. */
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    /** The models available from the API (empty if provider is Android). */
    var apiTtsModels: List<AudioModel> = emptyList()
        private set

    /**
     * Set when the last owning speak used Android and found no installed voice for
     * its [Language], so said nothing; null after any other owning speak.
     */
    @Volatile
    var lastLanguageUnavailable: Language? = null
        private set

    /** Structured failure from the last owning speak, or null after success/cancel. */
    @Volatile
    var lastFailure: TtsFailure? = null
        private set

    /**
     * Serializes all speaks (Android and API) so overlapping calls cannot
     * interleave bindings, utterance listeners, AudioTrack handles, or speaking state.
     */
    private val speakMutex = Mutex()
    private val requestLock = Any()
    private val nextRequestId = AtomicLong(0L)
    private var currentRequest: ActiveTtsRequest? = null

    /** Set on the last owning Android speak if a requested voice/engine fell back to another. */
    @Volatile
    var lastVoiceFallbackNotice: String? = null
        private set

    internal var trackPlayer: TtsAudioPlayer = AndroidTtsAudioPlayer(
        context = context,
        requestLock = requestLock,
        isRequestOwned = { req -> currentRequest === req && !req.cancelled }
    )

    /** How long the requested engine gets to initialize before giving up. */
    internal var primaryBindTimeoutMs = 5_000L

    /** Per candidate, matching the probe's fallback timeout. */
    internal var candidateBindTimeoutMs = 3_000L

    /** Maximum wait for `onStart` (or immediate completion/error) from Android TTS. */
    internal var utteranceStartTimeoutMs = 10_000L

    /** Last utterance ID sent to Android TTS (exposed for deterministic unit tests). */
    @Volatile
    internal var lastUtteranceId: String? = null
        private set

    /** Base wait for Android utterance completion, plus length-proportional allowance. */
    internal var utteranceTimeoutBaseMs = 15_000L
    internal var utteranceTimeoutPerCharMs = 200L
    internal var utteranceTimeoutMaxMs = 180_000L

    /** Slack after expected PCM duration waiting for AudioTrack marker callback. */
    internal var playbackTimeoutSlackMs = 1_500L

    /** Test seam invoked immediately before acquiring [requestLock] to publish `isSpeaking = true`. */
    @Volatile
    internal var beforeMarkSpeakingHook: (() -> Unit)? = null

    init {
        bindAndroidTts("")
    }

    private fun strings(): StringLookup = context.stringLookup()

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any): String =
        context.getString(id, *args)

    private fun buildAudioApi(baseUrl: String, apiKey: String): AudioApi? {
        val trimmed = baseUrl.trim()
        if (trimmed.isBlank() || trimmed.toHttpUrlOrNull() == null) return null
        return AudioApi(
            baseUrl = trimmed,
            apiKey = apiKey,
            timeoutSeconds = AudioApi.DEFAULT_SPEECH_TIMEOUT_SECONDS,
            connectTimeoutSeconds = AudioApi.DEFAULT_SPEECH_CONNECT_TIMEOUT_SECONDS,
            callTimeoutSeconds = speechCallTimeoutSeconds,
            onUnauthorized = onUnauthorized
        )
    }

    /** Bind Android text-to-speech to [engine] (blank = the phone's), dropping any earlier binding. */
    private fun bindAndroidTts(engine: String) {
        runCatching { androidTts?.shutdown() }
        androidReady = false
        lastInitError = null
        val gate = CompletableDeferred<Int>()
        ttsInitGate = gate
        androidEngine = engine
        androidTts = try {
            TextToSpeech(
                context,
                { status ->
                    // A binding replaced before it finished must not mark the new one ready.
                    if (gate === ttsInitGate) androidReady = status == TextToSpeech.SUCCESS
                    gate.complete(status)
                },
                engine.ifBlank { null }
            )
        } catch (e: Exception) {
            lastInitError = e.message ?: e.javaClass.simpleName
            gate.complete(INIT_EXCEPTION_STATUS)
            null
        }
    }

    /** Discover TTS models from the API, preserving HTTP/network/format errors. */
    suspend fun refreshApiModelsResult(): Result<List<AudioModel>> = withContext(Dispatchers.IO) {
        val api = audioApi ?: return@withContext Result.failure(
            TtsFailureException(
                configFailureForMissingApi(configuredApiProvider, configuredBaseUrl)
            )
        )
        api.listAudioModelsResult().map { models ->
            val tts = models.filter { it.category == ModelCategory.TTS }
            apiTtsModels = tts
            tts
        }
    }

    /** Discover TTS models from the API. Call after construction. */
    suspend fun refreshApiModels(): List<AudioModel> = refreshApiModelsResult().getOrDefault(emptyList())

    /** Set a different API base URL / key / provider at runtime (e.g. after settings change). */
    fun configureApi(baseUrl: String, apiKey: String, provider: AudioProvider = AudioProvider.API) {
        val trimmed = baseUrl.trim()
        configuredBaseUrl = trimmed
        configuredApiKey = apiKey
        configuredApiProvider = provider
        audioApi = buildAudioApi(trimmed, apiKey)
    }

    /**
     * Speak [text] using the given [provider], returning a structured [TtsResult].
     * Never silently swallows errors or `CancellationException`.
     */
    suspend fun speak(
        text: String,
        provider: AudioProvider = AudioProvider.ANDROID,
        apiModel: String = "",
        voice: String = "",
        language: Language = Language.ENGLISH,
        androidEngine: String = "",
        androidVoice: String = ""
    ): Boolean = speakResult(
        text = text,
        provider = provider,
        apiModel = apiModel,
        voice = voice,
        language = language,
        androidEngine = androidEngine,
        androidVoice = androidVoice
    ).isSuccess

    /**
     * Structured counterpart to [speak]. Stop or a newer request returns [TtsResult.Cancelled];
     * coroutine cancellation propagates [CancellationException].
     */
    internal data class SpeakRequest(
        val text: String,
        val provider: AudioProvider,
        val apiModel: String = "",
        val voice: String = "",
        val language: Language = Language.ENGLISH,
        val androidEngine: String = "",
        val androidVoice: String = "",
        val apiOverride: TtsApiOverride? = null
    )

    suspend fun speakResult(
        text: String,
        provider: AudioProvider = AudioProvider.ANDROID,
        apiModel: String = "",
        voice: String = "",
        language: Language = Language.ENGLISH,
        androidEngine: String = "",
        androidVoice: String = ""
    ): TtsResult = speakResultInternal(
        SpeakRequest(
            text = text,
            provider = provider,
            apiModel = apiModel,
            voice = voice,
            language = language,
            androidEngine = androidEngine,
            androidVoice = androidVoice
        )
    )

    internal suspend fun speakResultInternal(spec: SpeakRequest): TtsResult = withContext(Dispatchers.IO) {
        val text = spec.text
        val provider = spec.provider
        val apiModel = spec.apiModel
        val voice = spec.voice
        val language = spec.language
        val androidEngine = spec.androidEngine
        val androidVoice = spec.androidVoice
        val apiOverride = spec.apiOverride
        val request = claimRequest()
        var completed = false
        try {
            if (provider == AudioProvider.NONE) {
                val failure = TtsFailures.of(TtsFailureType.DISABLED, strings(), provider = provider)
                recordOutcomeIfCurrent(request, failure, missingLanguage = null)
                completed = true
                return@withContext TtsResult.Failure(failure)
            }
            val sanitized = SpeechTextSanitizer.sanitize(text)
            if (sanitized.isBlank()) {
                val failure = TtsFailures.of(TtsFailureType.EMPTY_TEXT, strings(), provider = provider)
                recordOutcomeIfCurrent(request, failure, missingLanguage = null)
                completed = true
                return@withContext TtsResult.Failure(failure)
            }
            val result = speakMutex.withLock {
                if (request.cancelled) return@withLock TtsResult.Cancelled
                currentCoroutineContext().ensureActive()
                beforeMarkSpeakingHook?.invoke()
                // Check ownership and publish isSpeaking under requestLock so a
                // concurrent stop() can never leave isSpeaking stuck true.
                val markedSpeaking = synchronized(requestLock) {
                    if (currentRequest !== request || request.cancelled) {
                        false
                    } else {
                        _isSpeaking.value = true
                        true
                    }
                }
                if (!markedSpeaking) return@withLock TtsResult.Cancelled
                if (provider != AudioProvider.ANDROID) {
                    lastLanguageUnavailable = null
                }
                when {
                    provider == AudioProvider.ANDROID ->
                        speakAndroidLocked(sanitized, language, androidEngine, androidVoice, request)
                    provider.isApiBased() ->
                        speakApiLocked(sanitized, provider, apiModel, voice, language, request, apiOverride)
                    else -> TtsResult.Failure(
                        TtsFailures.of(
                            TtsFailureType.CONFIG,
                            strings(),
                            detail = "unsupported provider $provider",
                            provider = provider
                        )
                    )
                }
            }
            if (request.cancelled && result !is TtsResult.Cancelled) {
                TtsResult.Cancelled
            } else {
                when (result) {
                    is TtsResult.Success -> recordOutcomeIfCurrent(
                        request,
                        failure = null,
                        missingLanguage = null,
                        fallbackNotice = result.fallbackNotice
                    )
                    is TtsResult.Cancelled -> Unit
                    is TtsResult.Failure -> recordOutcomeIfCurrent(
                        request,
                        result.failure,
                        missingLanguage = result.failure.missingLanguage
                    )
                }
                completed = true
                result
            }
        } catch (e: CancellationException) {
            cancelIfCurrent(request)
            throw e
        } catch (e: Exception) {
            val result = if (request.cancelled) {
                TtsResult.Cancelled
            } else {
                val failure = TtsFailures.fromThrowable(e, strings(), provider = provider)
                recordOutcomeIfCurrent(request, failure, missingLanguage = null)
                TtsResult.Failure(failure)
            }
            completed = true
            result
        } finally {
            if (!completed) {
                cancelIfCurrent(request)
            }
            request.setCancelHook(null)
            releaseIfCurrent(request)
        }
    }

    private fun claimRequest(): ActiveTtsRequest {
        val created = ActiveTtsRequest(nextRequestId.incrementAndGet())
        synchronized(requestLock) {
            // Cancel the previous request's scoped hook while holding requestLock
            // so the new request cannot become current or start audio before the
            // old utterance/track stop has been issued.
            currentRequest?.cancel()
            currentRequest = created
            lastVoiceFallbackNotice = null
        }
        return created
    }

    private fun cancelIfCurrent(request: ActiveTtsRequest) {
        synchronized(requestLock) {
            if (currentRequest === request) {
                request.cancel()
            }
        }
    }

    private fun stopBackendIfCurrent(request: ActiveTtsRequest) {
        synchronized(requestLock) {
            if (currentRequest === request) {
                request.stopBackendHook()
            }
        }
    }

    private fun recordOutcomeIfCurrent(
        request: ActiveTtsRequest,
        failure: TtsFailure?,
        missingLanguage: Language?,
        fallbackNotice: String? = null
    ) {
        synchronized(requestLock) {
            if (currentRequest === request && !request.cancelled) {
                lastFailure = failure
                lastLanguageUnavailable = missingLanguage
                lastVoiceFallbackNotice = fallbackNotice
            }
        }
    }

    private fun releaseIfCurrent(request: ActiveTtsRequest) {
        synchronized(requestLock) {
            if (currentRequest === request) {
                currentRequest = null
                _isSpeaking.value = false
            }
        }
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun speakAndroidLocked(
        text: String,
        language: Language,
        engine: String,
        voiceName: String,
        request: ActiveTtsRequest
    ): TtsResult {
        if (request.cancelled) return TtsResult.Cancelled
        lastLanguageUnavailable = null
        if (engine != requestedEngine) {
            requestedEngine = engine
            fallbackEngines.clear()
        }
        val preferred = fallbackEngines[language] ?: engine
        if (preferred != androidEngine || androidTts == null) bindAndroidTts(preferred)

        val primaryReady = readyAndroidTts(primaryBindTimeoutMs)
        if (request.cancelled) return TtsResult.Cancelled
        val initialTts = when (primaryReady) {
            is EngineReady.Ok -> primaryReady.tts
            is EngineReady.Failed -> return TtsResult.Failure(primaryReady.failure)
        }
        val resolved = resolveAndroidEngineForLanguage(
            initialTts,
            preferred,
            engine,
            language,
            request
        )
        val tts = when (resolved) {
            is EngineReady.Ok -> resolved.tts
            is EngineReady.Failed -> return TtsResult.Failure(resolved.failure)
        }
        if (request.cancelled) return TtsResult.Cancelled

        val utteranceId = "tts_${request.id}"
        lastUtteranceId = utteranceId
        val startedGate = CompletableDeferred<Unit>()
        val doneGate = CompletableDeferred<TtsResult>()
        tts.setOnUtteranceProgressListener(createAndroidUtteranceListener(utteranceId, request, startedGate, doneGate))

        val fallbackNotice = configureAndroidVoiceAndFallback(tts, engine, voiceName, language)
        val queueFailure = queueAndroidUtterance(tts, text, utteranceId, request, startedGate, doneGate)
        if (queueFailure != null) return queueFailure
        return awaitAndroidUtterance(text, request, startedGate, doneGate, fallbackNotice)
    }

    private suspend fun resolveAndroidEngineForLanguage(
        initialTts: TextToSpeech,
        preferred: String,
        engine: String,
        language: Language,
        request: ActiveTtsRequest
    ): EngineReady {
        // The requested engine has no voice for the language: ask the other
        // installed engines before giving up, and remember the winner. An
        // engine list that cannot even be read is unknown, not missing.
        val primaryLangStatus = runCatching { initialTts.setLanguage(language.locale) }.getOrNull()
            ?: return EngineReady.Failed(
                TtsFailures.of(
                    TtsFailureType.ENGINE_INIT,
                    strings(),
                    detail = "setLanguage threw",
                    provider = AudioProvider.ANDROID
                )
            )
        if (isAvailable(primaryLangStatus)) return EngineReady.Ok(initialTts)

        val alternatives = runCatching { initialTts.engines.orEmpty() }.getOrNull()
            ?: return EngineReady.Failed(
                TtsFailures.of(
                    TtsFailureType.ENGINE_INIT,
                    strings(),
                    detail = "could not query TTS engines",
                    provider = AudioProvider.ANDROID
                )
            )
        val activeId = preferred.takeIf { it.isNotBlank() }
            ?: runCatching { initialTts.defaultEngine }.getOrNull()
        val skipIds = ttsSkipIds(engine, fallbackEngines[language], activeId)
        var winner: String? = null
        var probed = false
        for (candidate in alternatives.map { it.name }.filter { it !in skipIds }) {
            if (request.cancelled) break
            bindAndroidTts(candidate)
            val alt = (readyAndroidTts(candidateBindTimeoutMs) as? EngineReady.Ok)?.tts ?: continue
            probed = true
            if (runCatching { isAvailable(alt.setLanguage(language.locale)) }.getOrDefault(false)) {
                winner = candidate
                break
            }
        }
        if (request.cancelled) return EngineReady.Ok(initialTts)
        if (winner == null) {
            fallbackEngines.remove(language)
            // Restore the requested engine so later speaks don't stay on the last failed probe.
            if (androidEngine != preferred) bindAndroidTts(preferred)
            return EngineReady.Failed(missingOrTimeoutEngineFailure(probed || alternatives.isEmpty(), language))
        }
        fallbackEngines[language] = winner
        return readyAndroidTts(primaryBindTimeoutMs)
    }

    private fun missingOrTimeoutEngineFailure(voiceMissing: Boolean, language: Language): TtsFailure =
        if (voiceMissing) {
            TtsFailures.of(
                TtsFailureType.VOICE_MISSING,
                strings(),
                detail = "missing voice for ${language.bcp47}",
                missingLanguage = language,
                provider = AudioProvider.ANDROID
            )
        } else {
            TtsFailures.of(
                TtsFailureType.TIMEOUT,
                strings(),
                detail = "candidate TTS engines did not initialize",
                provider = AudioProvider.ANDROID,
                messageOverride = str(R.string.tts_error_init_timeout)
            )
        }

    private fun createAndroidUtteranceListener(
        utteranceId: String,
        request: ActiveTtsRequest,
        startedGate: CompletableDeferred<Unit>,
        doneGate: CompletableDeferred<TtsResult>
    ): UtteranceProgressListener = object : UtteranceProgressListener() {
        override fun onStart(id: String?) {
            if (id != utteranceId) return
            startedGate.complete(Unit)
        }

        override fun onDone(id: String?) {
            if (id != utteranceId) return
            startedGate.complete(Unit)
            doneGate.complete(TtsResult.Success())
        }

        @Deprecated("Deprecated in Java")
        override fun onError(id: String?) {
            if (id != utteranceId) return
            startedGate.complete(Unit)
            doneGate.complete(
                TtsResult.Failure(TtsFailures.fromTtsCode(TextToSpeech.ERROR, strings(), AudioProvider.ANDROID))
            )
        }

        override fun onError(id: String?, errorCode: Int) {
            if (id != utteranceId) return
            startedGate.complete(Unit)
            doneGate.complete(
                TtsResult.Failure(TtsFailures.fromTtsCode(errorCode, strings(), AudioProvider.ANDROID))
            )
        }

        override fun onStop(id: String?, interrupted: Boolean) {
            if (id != utteranceId) return
            startedGate.complete(Unit)
            doneGate.complete(
                if (request.cancelled) {
                    TtsResult.Cancelled
                } else {
                    TtsResult.Failure(
                        TtsFailures.of(
                            TtsFailureType.PLAYBACK,
                            strings(),
                            detail = "utterance stopped (interrupted=$interrupted)",
                            provider = AudioProvider.ANDROID,
                            messageOverride = str(R.string.tts_error_interrupted)
                        )
                    )
                }
            )
        }
    }

    private fun configureAndroidVoiceAndFallback(
        tts: TextToSpeech,
        engine: String,
        voiceName: String,
        language: Language
    ): String? {
        // A voice picked for another language is left for when that one is spoken.
        var fallbackNotice: String? = null
        val activeEngineId = fallbackEngines[language]
        if (voiceName.isNotBlank()) {
            val voices = runCatching { tts.voices.orEmpty() }.getOrElse { emptyList() }
            val byName = voices.firstOrNull { it.name == voiceName }
            fallbackNotice = when {
                byName == null -> str(
                    R.string.tts_test_voice_fallback,
                    voiceName,
                    str(R.string.tts_test_fallback_not_found)
                )
                !language.matchesCode(byName.locale.toLanguageTag()) -> str(
                    R.string.tts_test_voice_fallback,
                    voiceName,
                    str(R.string.tts_test_fallback_wrong_language, str(language.nameRes))
                )
                else -> {
                    val setRes = runCatching { tts.setVoice(byName) }.getOrDefault(TextToSpeech.ERROR)
                    if (setRes != TextToSpeech.SUCCESS) {
                        str(
                            R.string.tts_test_voice_fallback,
                            voiceName,
                            str(R.string.tts_test_fallback_load_failed)
                        )
                    } else {
                        null
                    }
                }
            }
        }
        if (fallbackNotice == null && activeEngineId != null && activeEngineId != engine) {
            fallbackNotice = str(R.string.tts_test_engine_fallback, activeEngineId, str(language.nameRes))
        }
        return fallbackNotice
    }

    private fun queueAndroidUtterance(
        tts: TextToSpeech,
        text: String,
        utteranceId: String,
        request: ActiveTtsRequest,
        startedGate: CompletableDeferred<Unit>,
        doneGate: CompletableDeferred<TtsResult>
    ): TtsResult? {
        // Check ownership, register the scoped cancel hook, and queue tts.speak()
        // atomically under requestLock so stop() can never slip between the check
        // and queueing a cancelled utterance.
        val speakResult = synchronized(requestLock) {
            if (currentRequest !== request || request.cancelled) {
                return TtsResult.Cancelled
            }
            request.setCancelHook {
                runCatching { tts.stop() }
                startedGate.complete(Unit)
                doneGate.complete(TtsResult.Cancelled)
            }
            try {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            } catch (e: SecurityException) {
                return TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.PERMISSION,
                        strings(),
                        detail = e.message,
                        provider = AudioProvider.ANDROID
                    )
                )
            } catch (e: Exception) {
                return TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.PLAYBACK,
                        strings(),
                        detail = e.message,
                        provider = AudioProvider.ANDROID
                    )
                )
            }
        }
        return if (speakResult == TextToSpeech.SUCCESS) {
            null
        } else {
            TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.PLAYBACK,
                    strings(),
                    detail = "TextToSpeech.speak returned $speakResult",
                    ttsCode = speakResult,
                    provider = AudioProvider.ANDROID
                )
            )
        }
    }

    private suspend fun awaitAndroidUtterance(
        text: String,
        request: ActiveTtsRequest,
        startedGate: CompletableDeferred<Unit>,
        doneGate: CompletableDeferred<TtsResult>,
        fallbackNotice: String?
    ): TtsResult {
        val startSeen = withTimeoutOrNull(utteranceStartTimeoutMs) { startedGate.await() }
        if (request.cancelled) return TtsResult.Cancelled
        if (startSeen == null && !doneGate.isCompleted) {
            stopBackendIfCurrent(request)
            return TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.TIMEOUT,
                    strings(),
                    detail = "utterance onStart timeout",
                    provider = AudioProvider.ANDROID,
                    messageOverride = str(R.string.tts_error_callback_timeout)
                )
            )
        }

        val completionTimeoutMs = (utteranceTimeoutBaseMs + text.length * utteranceTimeoutPerCharMs)
            .coerceIn(utteranceTimeoutBaseMs, utteranceTimeoutMaxMs)
        val outcome = withTimeoutOrNull(completionTimeoutMs) { doneGate.await() }
            ?: if (request.cancelled) {
                TtsResult.Cancelled
            } else {
                stopBackendIfCurrent(request)
                TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.TIMEOUT,
                        strings(),
                        detail = "utterance completion timeout",
                        provider = AudioProvider.ANDROID,
                        messageOverride = str(R.string.tts_error_callback_timeout)
                    )
                )
            }
        if (outcome is TtsResult.Success) {
            synchronized(requestLock) {
                if (currentRequest === request && !request.cancelled) {
                    lastVoiceFallbackNotice = fallbackNotice
                }
            }
            return TtsResult.Success(fallbackNotice = fallbackNotice)
        }
        return outcome
    }

    private sealed class EngineReady {
        data class Ok(val tts: TextToSpeech) : EngineReady()
        data class Failed(val failure: TtsFailure) : EngineReady()
    }

    private suspend fun readyAndroidTts(timeoutMs: Long): EngineReady {
        val tts = androidTts ?: return EngineReady.Failed(
            TtsFailures.of(
                TtsFailureType.ENGINE_INIT,
                strings(),
                detail = lastInitError ?: "TextToSpeech unavailable",
                provider = AudioProvider.ANDROID,
                messageOverride = str(R.string.tts_error_init_failed)
            )
        )
        if (!androidReady) {
            val status = withTimeoutOrNull(timeoutMs) { ttsInitGate.await() }
                ?: return EngineReady.Failed(
                    TtsFailures.of(
                        TtsFailureType.TIMEOUT,
                        strings(),
                        detail = "TTS bind timeout after ${timeoutMs}ms",
                        provider = AudioProvider.ANDROID,
                        messageOverride = str(R.string.tts_error_init_timeout)
                    )
                )
            if (status != TextToSpeech.SUCCESS) {
                return EngineReady.Failed(
                    TtsFailures.of(
                        TtsFailureType.ENGINE_INIT,
                        strings(),
                        detail = lastInitError ?: "onInit status=$status",
                        ttsCode = status,
                        provider = AudioProvider.ANDROID,
                        messageOverride = str(R.string.tts_error_init_failed)
                    )
                )
            }
        }
        return if (androidReady) {
            EngineReady.Ok(tts)
        } else {
            EngineReady.Failed(
                TtsFailures.of(
                    TtsFailureType.ENGINE_INIT,
                    strings(),
                    detail = lastInitError ?: "TTS not ready",
                    provider = AudioProvider.ANDROID,
                    messageOverride = str(R.string.tts_error_init_failed)
                )
            )
        }
    }

    private fun isAvailable(result: Int): Boolean =
        result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED

    private fun configFailureForMissingApi(provider: AudioProvider, baseUrl: String): TtsFailure {
        val trimmed = baseUrl.trim()
        return when {
            provider == AudioProvider.SAMOSA_AI ->
                TtsFailures.of(
                    TtsFailureType.CONFIG,
                    strings(),
                    detail = "Samosa TTS base URL missing",
                    provider = provider,
                    messageOverride = str(R.string.tts_error_samosa_auth)
                )
            trimmed.isBlank() ->
                TtsFailures.of(
                    TtsFailureType.CONFIG,
                    strings(),
                    detail = "TTS base URL blank",
                    provider = provider,
                    messageOverride = str(R.string.tts_error_api_url_missing)
                )
            else ->
                TtsFailures.of(
                    TtsFailureType.CONFIG,
                    strings(),
                    detail = "TTS base URL invalid",
                    provider = provider,
                    messageOverride = str(R.string.tts_error_api_url_invalid)
                )
        }
    }

    @Suppress("ReturnCount")
    private suspend fun speakApiLocked(
        text: String,
        provider: AudioProvider,
        model: String,
        voice: String,
        language: Language,
        request: ActiveTtsRequest,
        apiOverride: TtsApiOverride?
    ): TtsResult {
        val effectiveProvider = apiOverride?.provider ?: provider
        val effectiveBaseUrl = (apiOverride?.baseUrl ?: configuredBaseUrl).trim()
        val api = if (apiOverride != null) {
            buildAudioApi(effectiveBaseUrl, apiOverride.apiKey)
        } else {
            audioApi
        } ?: return TtsResult.Failure(configFailureForMissingApi(effectiveProvider, effectiveBaseUrl))

        val trimmedModel = model.trim()
        if (trimmedModel.isBlank()) {
            return TtsResult.Failure(
                TtsFailures.of(
                    TtsFailureType.CONFIG,
                    strings(),
                    detail = "TTS model blank",
                    provider = effectiveProvider,
                    messageOverride = str(R.string.tts_error_api_model_missing)
                )
            )
        }
        val effectiveVoice = voice.trim().ifBlank {
            apiTtsModels.firstOrNull { it.id == trimmedModel }?.defaultVoiceFor(language) ?: "af_heart"
        }
        if (request.cancelled) return TtsResult.Cancelled

        val result = api.synthesizeCancellable(
            text = text,
            model = trimmedModel,
            voice = effectiveVoice,
            onCallCreated = { call ->
                request.setCancelHook { call.cancel() }
            },
            isCallerCancelled = { request.cancelled }
        )
        request.setCancelHook(null)
        if (request.cancelled) return TtsResult.Cancelled

        val audioBytes = result.getOrElse { err ->
            if (err is CancellationException) {
                return if (request.cancelled) TtsResult.Cancelled else throw err
            }
            return TtsResult.Failure(TtsFailures.fromThrowable(err, strings(), provider = effectiveProvider))
        }

        val parsed = when (val p = TtsAudioParser.parseWav(audioBytes)) {
            is AudioParseResult.Valid -> p.audio
            is AudioParseResult.Invalid -> {
                val messageRes = when (p.reason) {
                    AudioInvalidReason.EMPTY -> R.string.tts_error_audio_empty
                    AudioInvalidReason.MALFORMED -> R.string.tts_error_audio_invalid
                    AudioInvalidReason.UNSUPPORTED -> R.string.tts_error_audio_unsupported
                }
                return TtsResult.Failure(
                    TtsFailures.of(
                        TtsFailureType.INVALID_AUDIO,
                        strings(),
                        detail = p.detail,
                        provider = effectiveProvider,
                        messageOverride = str(messageRes)
                    )
                )
            }
        }

        if (request.cancelled) return TtsResult.Cancelled
        return trackPlayer.play(parsed, request, strings(), playbackTimeoutSlackMs)
    }

    /** Stop any ongoing speech (both providers) and cancel only the owning in-flight request. */
    fun stop() {
        synchronized(requestLock) {
            val toCancel = currentRequest
            currentRequest = null
            _isSpeaking.value = false
            toCancel?.cancel()
        }
    }

    /** Release resources. */
    fun shutdown() {
        stop()
        synchronized(requestLock) {
            runCatching { androidTts?.shutdown() }
            androidTts = null
            androidReady = false
        }
    }

    private companion object {
        const val INIT_EXCEPTION_STATUS = -999
    }
}

/**
 * Engine ids the fallback probe skips: the request, a memoized winner being
 * re-probed, and the engine actually bound. Kept pure for tests — blank means
 * "the phone default", which is never an installed engine id.
 */
internal fun ttsSkipIds(requested: String, memoized: String?, activeId: String?): Set<String> =
    setOfNotNull(
        requested.takeIf { it.isNotBlank() },
        memoized?.takeIf { it.isNotBlank() },
        activeId?.takeIf { it.isNotBlank() }
    )
