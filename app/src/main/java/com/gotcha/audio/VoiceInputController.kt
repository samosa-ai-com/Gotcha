package com.gotcha.audio

import android.content.Context
import android.util.Log
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.StringLookup
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Which stage a voice-input surface is in. */
enum class VoiceInputPhase { IDLE, RECORDING, TRANSCRIBING, FAILED }

/**
 * The sticky failure a surface shows until the user retries or cancels.
 * [canRetry] means the audio is still on disk and Retry re-transcribes it.
 * [requiresReRecord] means there is no usable audio file to retry (such as an
 * Android recognizer session, a missing file, or a zero-byte recording), so the
 * only way forward is to speak again — the UI must say so instead of pretending
 * a retry will replay the same recording.
 */
data class VoiceFailureUi(
    val recordingId: String,
    val origin: VoiceOrigin,
    val message: String,
    val detail: String? = null,
    val partialTranscript: String = "",
    val canRetry: Boolean = false,
    val requiresReRecord: Boolean = false,
    val attempts: Int = 0,
    val createdAtMs: Long = 0L
)

data class VoiceInputUiState(
    val phase: VoiceInputPhase = VoiceInputPhase.IDLE,
    val recordingId: String? = null,
    val failure: VoiceFailureUi? = null
)

/** A recording whose file is already reserved on disk and can be written to. */
data class VoiceCapture(val recording: VoiceRecording, val file: File)

/**
 * Owns the whole voice-input lifecycle away from short-lived UI objects:
 * recording state, the transcription job, the durable recording, and the
 * failure that stays on screen until the user acts.
 *
 * App-scoped on purpose. A transcription started from the chat keeps running
 * when the Activity is recreated, and a failure is re-read from
 * [VoiceRecordingStore] on the next launch so the user can retry the same file
 * instead of recording again.
 */
@Suppress("TooManyFunctions")
class VoiceInputController(
    private val store: VoiceRecordingStore,
    private val settingsProvider: () -> Settings,
    private val stringLookup: () -> StringLookup,
    private val scope: CoroutineScope,
    /** Tests want the scan before they assert; the app scans on its IO scope. */
    restoreOnInit: Boolean = true
) {

    /**
     * Invoked when a retry is rejected for missing or expired credentials, so
     * the owner can start the same sign-in recovery the live flows use.
     */
    @Volatile
    var onUnauthorized: (() -> Unit)? = null

    private val _states = MutableStateFlow<Map<VoiceOrigin, VoiceInputUiState>>(emptyMap())

    /** Per-origin UI state. Surfaces pick their own origin out of the map. */
    val states: StateFlow<Map<VoiceOrigin, VoiceInputUiState>> = _states.asStateFlow()

    /** One in-flight job per recording; concurrent callers race on this safely. */
    private val jobs = ConcurrentHashMap<String, Job>()

    /**
     * Synchronous listeners for surfaces that mirror voice state into their own
     * state holder. A plain listener rather than a collector on purpose: a
     * never-ending `viewModelScope` child would keep a ViewModel's job tree
     * alive and break hosts that wait for their children to finish.
     */
    private val stateDispatchLock = Any()

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Map<VoiceOrigin, VoiceInputUiState>) -> Unit>()

    /** Registers [listener], called with the current state at once and on every change. */
    fun addListener(listener: (Map<VoiceOrigin, VoiceInputUiState>) -> Unit): AutoCloseable {
        synchronized(stateDispatchLock) {
            listeners.add(listener)
            listener(_states.value)
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    init {
        // Disk scan: never on the caller's thread when the app builds this
        // lazily from a screen. Tests opt into the synchronous path.
        if (restoreOnInit) restore() else scope.launch { restore() }
    }

    /**
     * Re-reads recordings left on disk by an earlier process. Anything failed
     * or captured-but-unsent comes back as a sticky failure so it can't be
     * forgotten in a corner of the filesystem.
     */
    fun restore() {
        val recovered = runCatching { store.recover() }
            .onFailure { Log.w(TAG, "Could not scan stored voice recordings", it) }
            .getOrDefault(emptyList())
        // A process restart cannot have a live call: the call window that owned
        // a CALL_PTT / CALL_HANDS_FREE recording is gone with the old process,
        // so the chat is the only surface that can show it. Move those
        // recordings before the states are seeded, unless a capture is already
        // running (this scan can race a call started during app startup).
        val callOrigins = setOf(VoiceOrigin.CALL_PTT, VoiceOrigin.CALL_HANDS_FREE)
        val capturing = _states.value.values.any {
            it.phase == VoiceInputPhase.RECORDING || it.phase == VoiceInputPhase.TRANSCRIBING
        }
        val owned = if (capturing || recovered.none { it.origin in callOrigins }) {
            recovered
        } else {
            recovered.map { recording ->
                if (recording.origin !in callOrigins) {
                    recording
                } else {
                    store.update(recording.id) { it.copy(origin = VoiceOrigin.CHAT) } ?: recording
                }
            }
        }
        // Newest last: if two attempts for one origin are on disk, the latest
        // failure is the one the card shows. Never overwrite an origin that is
        // actively recording or transcribing right now — checked atomically
        // inside setStateIfInactive so an origin started concurrently on Main
        // cannot be clobbered by this IO scan.
        owned.filter { it.isPending }.reversed().forEach { recording ->
            val currentPhase = _states.value[recording.origin]?.phase
            if (currentPhase == VoiceInputPhase.RECORDING || currentPhase == VoiceInputPhase.TRANSCRIBING) {
                return@forEach
            }
            val failure = recording.failure?.let { SttFailures.fromStored(it, stringLookup()) }
                ?: SttFailures.of(SttFailureType.UNKNOWN, stringLookup()).copy(
                    message = stringLookup()(com.gotcha.R.string.voice_error_interrupted)
                )
            setFailure(recording, failure, skipIfActive = true)
        }
    }

    // ---- Capture ----

    /** Reserves a durable file for a recorder. Null when there is no room. */
    fun beginCapture(
        origin: VoiceOrigin,
        provider: AudioProvider,
        model: String,
        language: String,
        contentType: String = "audio/m4a",
        baseUrl: String = ""
    ): VoiceCapture? {
        val recording = store.create(
            origin = origin,
            provider = provider,
            model = model,
            language = language,
            contentType = contentType,
            hasAudio = true,
            baseUrl = baseUrl
        )
        if (recording == null) {
            setFailure(
                origin = origin,
                failure = SttFailures.of(SttFailureType.STORAGE, stringLookup()),
                recordingId = null
            )
            return null
        }
        setState(origin, VoiceInputUiState(phase = VoiceInputPhase.RECORDING, recordingId = recording.id))
        return VoiceCapture(recording, store.audioFile(recording))
    }

    /**
     * Registers an Android `SpeechRecognizer` session. There is no audio to
     * keep — the recognizer owns the stream — so only the transcript and the
     * failure are durable.
     */
    fun beginRecognizer(
        origin: VoiceOrigin,
        provider: AudioProvider,
        model: String,
        language: String,
        partialTranscript: String = "",
        baseUrl: String = ""
    ): VoiceRecording? {
        val recording = store.create(
            origin = origin,
            provider = provider,
            model = model,
            language = language,
            hasAudio = false,
            baseUrl = baseUrl,
            partialTranscript = partialTranscript
        )
        if (recording == null) {
            setFailure(
                origin = origin,
                failure = SttFailures.of(SttFailureType.STORAGE, stringLookup()),
                recordingId = null
            )
            return null
        }
        setState(origin, VoiceInputUiState(phase = VoiceInputPhase.RECORDING, recordingId = recording.id))
        return recording
    }

    /**
     * The recorder stopped: the audio is complete and ready to transcribe.
     * Pass [nextPhase] = [VoiceInputPhase.TRANSCRIBING] when transcription starts
     * immediately so the mic indicator does not blink back to idle in between.
     */
    fun markCaptured(
        capture: VoiceCapture,
        durationMs: Long,
        nextPhase: VoiceInputPhase = VoiceInputPhase.IDLE
    ): VoiceRecording {
        val updated = store.update(capture.recording.id) {
            it.copy(state = VoiceRecordingState.READY, durationMs = durationMs)
        } ?: capture.recording.copy(state = VoiceRecordingState.READY, durationMs = durationMs)
        setState(updated.origin, VoiceInputUiState(phase = nextPhase, recordingId = updated.id))
        return updated
    }

    /**
     * Marks [recording] as transcribing in UI state (for example while the
     * recorder stops or Android's recognizer finalizes/cleans its transcript)
     * without rewriting its durable state on disk.
     */
    fun markTranscribing(recording: VoiceRecording) {
        setState(
            recording.origin,
            VoiceInputUiState(phase = VoiceInputPhase.TRANSCRIBING, recordingId = recording.id)
        )
    }

    // ---- Transcription ----

    /**
     * Transcribes [recording] from its saved audio. [transcriber] is the
     * caller's engine (so each flow keeps its own provider wiring); failures
     * keep the file, successes delete it once [onResult] has run.
     */
    fun transcribe(
        recording: VoiceRecording,
        transcriber: suspend (File) -> Result<String>,
        onResult: ((Result<String>) -> Unit)? = null
    ) {
        if (!recording.hasAudio) {
            setFailure(recording, SttFailures.of(SttFailureType.MISSING_AUDIO, stringLookup()))
            return
        }
        if (jobs[recording.id]?.isActive == true) return
        val file = store.audioFile(recording)
        if (!file.isFile || file.length() == 0L) {
            val isZeroByte = file.isFile
            val failure = SttFailures.of(
                type = if (isZeroByte) SttFailureType.EMPTY_AUDIO else SttFailureType.MISSING_AUDIO,
                strings = stringLookup(),
                detail = if (isZeroByte) "zero-byte file: ${file.name}" else "missing file: ${file.name}"
            )
            store.update(recording.id) {
                it.copy(
                    state = VoiceRecordingState.FAILED,
                    failure = failure.stored(recording.provider)
                )
            }
            setFailure(recording, failure)
            onResult?.invoke(Result.failure(SttFailureException(failure)))
            return
        }

        val started = store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.TRANSCRIBING,
                attempts = it.attempts + 1,
                failure = null
            )
        } ?: recording.copy(state = VoiceRecordingState.TRANSCRIBING, attempts = recording.attempts + 1)
        setState(started.origin, VoiceInputUiState(phase = VoiceInputPhase.TRANSCRIBING, recordingId = started.id))

        // LAZY so the job is registered before it can run: Cancel, which
        // removes the very same entry, must never race a job that already
        // published its result.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                transcriber(file)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancel deletes the recording and clears the card; a cancelled
                // job must not resurrect a failure pointing at a deleted file.
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            // The user may have cancelled (or a newer attempt replaced this
            // job) while the endpoint was answering. Nothing may be published
            // or delivered for a recording that is no longer ours.
            val stillCurrent = jobs[started.id] === currentCoroutineContext()[Job] &&
                store.load(started.id) != null
            if (!stillCurrent) return@launch
            val text = outcome.getOrNull()
            if (outcome.isSuccess && !text.isNullOrBlank()) {
                store.update(started.id) {
                    it.copy(state = VoiceRecordingState.TRANSCRIBED, failure = null)
                }
                onResult?.invoke(Result.success(text))
                // Hand-off confirmed: the audio is no longer needed. Without a
                // listener the recording stays on disk (recoverable), never lost.
                if (onResult != null) store.delete(started)
                clear(started.origin)
            } else {
                val failure = if (outcome.isSuccess) {
                    SttFailures.of(SttFailureType.EMPTY_TRANSCRIPT, stringLookup())
                } else {
                    SttFailures.fromThrowable(outcome.exceptionOrNull(), stringLookup())
                }
                fail(started, failure, partial = started.partialTranscript)
                onResult?.invoke(Result.failure(SttFailureException(failure)))
            }
            jobs.remove(started.id)
        }
        jobs[started.id] = job
        job.start()
    }

    /**
     * Retries the SAME saved file, using its recorded provider/model/language
     * and falling back to the current settings when the sidecar has none.
     * Returns false when there is no audio to retry (see [VoiceFailureUi.requiresReRecord]).
     */
    fun retry(
        recordingId: String,
        onResult: ((Result<String>) -> Unit)? = null,
        transcriber: (suspend (File) -> Result<String>)? = null
    ): Boolean {
        val recording = store.load(recordingId) ?: return false
        if (!recording.hasAudio) {
            store.update(recordingId) {
                it.copy(
                    state = VoiceRecordingState.FAILED,
                    failure = StoredFailure(
                        SttFailureType.MISSING_AUDIO.name,
                        provider = recording.provider
                    )
                )
            }
            setFailure(recording, SttFailures.of(SttFailureType.MISSING_AUDIO, stringLookup()))
            return false
        }
        transcribe(recording, transcriber ?: defaultTranscriber(recording), onResult)
        return true
    }

    /** Explicitly discards a recording and its failure. The only deleting action. */
    fun cancel(recordingId: String?, origin: VoiceOrigin? = null) {
        if (recordingId != null) {
            jobs.remove(recordingId)?.cancel()
            val recording = store.load(recordingId)
            if (recording != null) {
                store.delete(recording)
                clear(recording.origin)
                return
            }
        }
        if (origin != null) clear(origin)
    }

    fun state(origin: VoiceOrigin): VoiceInputUiState = _states.value[origin] ?: VoiceInputUiState()

    /**
     * Hands a recording to another surface when the surface that owned it goes
     * away (a call ends or is interrupted). Nothing is deleted:
     *
     * - in-flight audio becomes READY-with-a-failure (retryable), never a loss;
     * - an existing failure keeps its type;
     * - a recognizer session keeps its partial transcript;
     * - only a recording with no audio, no partial and no failure is dropped,
     *   because there is literally nothing to preserve.
     *
     * Returns the moved recording, or null when there was nothing to keep.
     */
    fun detach(recordingId: String, target: VoiceOrigin, partial: String = ""): VoiceRecording? {
        // A transcription still running belongs to the closed surface; stop it
        // so it can't deliver into a dead call. The audio stays.
        jobs.remove(recordingId)?.cancel()
        val recording = store.load(recordingId) ?: return null
        val file = store.audioFile(recording)
        val hasBytes = recording.hasAudio && file.isFile && file.length() > 0
        val keptPartial = partial.ifBlank { recording.partialTranscript }
        val failure = recording.failure
            ?: if (hasBytes || keptPartial.isNotBlank()) {
                StoredFailure(
                    SttFailureType.INTERRUPTED.name,
                    provider = recording.provider
                )
            } else {
                null
            }
        if (failure == null) {
            store.delete(recording)
            clear(recording.origin)
            return null
        }
        val updated = store.update(recordingId) {
            it.copy(
                origin = target,
                state = VoiceRecordingState.FAILED,
                failure = failure,
                partialTranscript = keptPartial
            )
        } ?: recording.copy(
            origin = target,
            state = VoiceRecordingState.FAILED,
            failure = failure,
            partialTranscript = keptPartial
        )
        clear(recording.origin)
        setFailure(updated, SttFailures.fromStored(failure, stringLookup()))
        return updated
    }

    /** Clears a failure that has no recording behind it (mic refused, no space). */
    fun clearOrigin(origin: VoiceOrigin) {
        clear(origin)
    }

    /** Records a failure that happened before any audio existed (mic refused, etc.). */
    fun failWithoutRecording(origin: VoiceOrigin, failure: SttFailure) {
        setFailure(origin = origin, failure = failure, recordingId = null)
    }

    fun fail(
        recording: VoiceRecording,
        failure: SttFailure,
        partial: String = recording.partialTranscript
    ) {
        val stored = store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = failure.stored(recording.provider),
                partialTranscript = partial.ifBlank { it.partialTranscript }
            )
        } ?: recording.copy(
            state = VoiceRecordingState.FAILED,
            failure = failure.stored(recording.provider),
            partialTranscript = partial
        )
        setFailure(stored, failure)
    }

    /** Discards the recording after a successful hand-off. */
    fun succeed(recording: VoiceRecording) {
        store.delete(recording)
        clear(recording.origin)
    }

    // ---- Internals ----

    private fun setFailure(
        recording: VoiceRecording,
        failure: SttFailure,
        skipIfActive: Boolean = false
    ) {
        val file = store.audioFile(recording)
        val fileExists = file.isFile
        val fileLength = if (fileExists) file.length() else 0L
        val audioAvailable = recording.hasAudio && fileExists && fileLength > 0L &&
            failure.type != SttFailureType.EMPTY_AUDIO &&
            failure.type != SttFailureType.MISSING_AUDIO
        val displayMessage = SttFailures.cardMessage(
            failure = failure,
            audioAvailable = audioAvailable,
            recordingHasAudio = recording.hasAudio,
            fileExists = fileExists,
            strings = stringLookup()
        )
        val diagnosticDetail = diagnosticDetailOf(failure, displayMessage)
        Log.w(
            TAG,
            "Voice failure origin=${recording.origin} id=${recording.id} type=${failure.type} " +
                "http=${failure.httpCode} code=${failure.recognizerCode} audioAvailable=$audioAvailable " +
                "detail=${diagnosticDetail ?: displayMessage}"
        )
        val next = VoiceInputUiState(
            phase = VoiceInputPhase.FAILED,
            recordingId = recording.id,
            failure = VoiceFailureUi(
                recordingId = recording.id,
                origin = recording.origin,
                message = displayMessage,
                detail = diagnosticDetail,
                partialTranscript = recording.partialTranscript,
                canRetry = audioAvailable,
                requiresReRecord = !audioAvailable,
                attempts = recording.attempts,
                createdAtMs = recording.createdAtMs
            )
        )
        if (skipIfActive) {
            setStateIfInactive(recording.origin, next)
        } else {
            setState(recording.origin, next)
        }
    }

    private fun setFailure(
        origin: VoiceOrigin,
        failure: SttFailure,
        recordingId: String?
    ) {
        val displayMessage = SttFailures.cardMessage(
            failure = failure,
            audioAvailable = false,
            recordingHasAudio = false,
            fileExists = false,
            strings = stringLookup()
        )
        val diagnosticDetail = diagnosticDetailOf(failure, displayMessage)
        Log.w(
            TAG,
            "Voice failure origin=$origin id=${recordingId.orEmpty()} type=${failure.type} " +
                "http=${failure.httpCode} code=${failure.recognizerCode} audioAvailable=false " +
                "detail=${diagnosticDetail ?: displayMessage}"
        )
        setState(
            origin,
            VoiceInputUiState(
                phase = VoiceInputPhase.FAILED,
                recordingId = recordingId,
                failure = VoiceFailureUi(
                    recordingId = recordingId.orEmpty(),
                    origin = origin,
                    message = displayMessage,
                    detail = diagnosticDetail,
                    canRetry = false,
                    requiresReRecord = true
                )
            )
        )
    }

    private fun diagnosticDetailOf(failure: SttFailure, displayMessage: String): String? =
        listOfNotNull(
            failure.message.takeIf { it.isNotBlank() && it != displayMessage },
            failure.detail?.takeIf { it.isNotBlank() }
        ).distinct().joinToString(" | ").ifBlank { null }

    private fun notifyListeners() {
        listeners.forEach { listener ->
            runCatching { listener(_states.value) }
                .onFailure { Log.w(TAG, "Voice state listener failed", it) }
        }
    }

    private fun setState(origin: VoiceOrigin, state: VoiceInputUiState) {
        synchronized(stateDispatchLock) {
            _states.update { it + (origin to state) }
            notifyListeners()
        }
    }

    /**
     * Atomically installs [state] for [origin] only while [origin] is neither
     * `RECORDING` nor `TRANSCRIBING`, and delivers listener notifications under
     * [stateDispatchLock] so a delayed failure update can never overwrite a
     * newer active state in a listener.
     */
    private fun setStateIfInactive(origin: VoiceOrigin, state: VoiceInputUiState): Boolean {
        synchronized(stateDispatchLock) {
            val phase = _states.value[origin]?.phase
            if (phase == VoiceInputPhase.RECORDING || phase == VoiceInputPhase.TRANSCRIBING) {
                return false
            }
            _states.update { it + (origin to state) }
            notifyListeners()
            return true
        }
    }

    private fun clear(origin: VoiceOrigin) {
        setState(origin, VoiceInputUiState())
    }

    /**
     * Builds the retry path from the sidecar's metadata: the endpoint recorded
     * with the audio is used while the provider still matches. A credential is
     * never stored in the sidecar, so the current key for that same provider is
     * used; if the provider changed, the current settings win end to end.
     */
    private fun defaultTranscriber(recording: VoiceRecording): suspend (File) -> Result<String> = { file ->
        withContext(Dispatchers.IO) {
            val settings = settingsProvider()
            val recorded = runCatching { AudioProvider.valueOf(recording.provider) }.getOrNull()
            val recordedStillSelected = recorded != null && recorded.isApiBased() &&
                recorded == settings.sttProvider
            val baseUrl = if (recordedStillSelected) {
                recording.baseUrl.ifBlank { settings.effectiveSttBaseUrl }
            } else {
                settings.effectiveSttBaseUrl
            }
            if (baseUrl.isBlank()) {
                Result.failure(
                    SttFailureException(
                        SttFailures.of(SttFailureType.CONFIG, stringLookup(), detail = "STT base URL blank")
                    )
                )
            } else {
                val model = recording.model.ifBlank { settings.sttApiModel }
                if (model.isBlank()) {
                    Result.failure(
                        SttFailureException(
                            SttFailures.of(SttFailureType.CONFIG, stringLookup(), detail = "STT model blank")
                        )
                    )
                } else {
                    val language = recording.language.ifBlank {
                        settings.sttLanguage.ifBlank { settings.effectiveVoiceLanguage.iso639 }
                    }
                    val contentType = recording.contentType.ifBlank {
                        VoiceRecordingStore.contentTypeFor(file.extension)
                    }
                    AudioApi(
                        baseUrl = baseUrl,
                        apiKey = settings.effectiveSttApiKey,
                        onUnauthorized = onUnauthorized
                    ).transcribe(
                        audioFile = file,
                        model = model,
                        language = language,
                        contentType = contentType
                    )
                }
            }
        }
    }

    companion object {
        private const val TAG = "VoiceInputController"

        @Volatile
        private var instance: VoiceInputController? = null

        /** Test seam: lets a test drive a controller with its own store and scope. */
        @Volatile
        private var testInstance: VoiceInputController? = null

        /** The app-wide controller, so jobs and failures outlive any one screen. */
        fun of(context: Context): VoiceInputController = testInstance ?: instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

        private fun build(appContext: Context): VoiceInputController {
            val repository = SettingsRepository(appContext)
            return VoiceInputController(
                store = VoiceRecordingStore(appContext),
                settingsProvider = { repository.load() },
                stringLookup = { appContext.stringLookup() },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                restoreOnInit = false
            )
        }

        internal fun installForTests(controller: VoiceInputController?) {
            testInstance = controller
        }

        internal fun resetForTests() {
            testInstance = null
            instance = null
        }
    }
}
