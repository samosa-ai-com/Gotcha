package com.gotcha.audio

import android.content.Context
import android.util.Log
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.i18n.StringLookup
import com.gotcha.i18n.stringLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Which stage a voice-input surface is in. */
enum class VoiceInputPhase { IDLE, RECORDING, TRANSCRIBING, FAILED }

/**
 * The sticky failure a surface shows until the user retries or cancels.
 * [canRetry] means the audio is still on disk and Retry re-transcribes it.
 * [requiresReRecord] means Android's recognizer gave us no audio at all, so the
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
class VoiceInputController(
    private val store: VoiceRecordingStore,
    private val settingsProvider: () -> Settings,
    private val stringLookup: () -> StringLookup,
    private val scope: CoroutineScope
) {

    private val _states = MutableStateFlow<Map<VoiceOrigin, VoiceInputUiState>>(emptyMap())

    /** Per-origin UI state. Surfaces pick their own origin out of the map. */
    val states: StateFlow<Map<VoiceOrigin, VoiceInputUiState>> = _states.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()

    /**
     * Synchronous listeners for surfaces that mirror voice state into their own
     * state holder. A plain listener rather than a collector on purpose: a
     * never-ending `viewModelScope` child would keep a ViewModel's job tree
     * alive and break hosts that wait for their children to finish.
     */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Map<VoiceOrigin, VoiceInputUiState>) -> Unit>()

    /** Registers [listener], called with the current state at once and on every change. */
    fun addListener(listener: (Map<VoiceOrigin, VoiceInputUiState>) -> Unit): AutoCloseable {
        listeners.add(listener)
        listener(_states.value)
        return AutoCloseable { listeners.remove(listener) }
    }

    init {
        restore()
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
        recovered.filter { it.isPending }.forEach { recording ->
            val failure = recording.failure?.let { SttFailures.fromStored(it, stringLookup()) }
                ?: SttFailures.of(SttFailureType.UNKNOWN, stringLookup()).copy(
                    message = stringLookup()(com.gotcha.R.string.voice_error_interrupted)
                )
            setFailure(recording, failure)
        }
    }

    // ---- Capture ----

    /** Reserves a durable file for a recorder. Null when there is no room. */
    fun beginCapture(
        origin: VoiceOrigin,
        provider: AudioProvider,
        model: String,
        language: String,
        contentType: String = "audio/m4a"
    ): VoiceCapture? {
        val recording = store.create(
            origin = origin,
            provider = provider,
            model = model,
            language = language,
            contentType = contentType,
            hasAudio = true
        )
        if (recording == null) {
            setFailure(
                origin = origin,
                message = stringLookup()(com.gotcha.R.string.voice_error_storage),
                type = SttFailureType.STORAGE,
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
        language: String
    ): VoiceRecording? {
        val recording = store.create(
            origin = origin,
            provider = provider,
            model = model,
            language = language,
            hasAudio = false
        )
        if (recording != null) {
            setState(origin, VoiceInputUiState(phase = VoiceInputPhase.RECORDING, recordingId = recording.id))
        }
        return recording
    }

    /** The recorder stopped: the audio is complete and ready to transcribe. */
    fun markCaptured(capture: VoiceCapture, durationMs: Long): VoiceRecording {
        val updated = store.update(capture.recording.id) {
            it.copy(state = VoiceRecordingState.READY, durationMs = durationMs)
        } ?: capture.recording.copy(state = VoiceRecordingState.READY, durationMs = durationMs)
        setState(updated.origin, VoiceInputUiState(phase = VoiceInputPhase.IDLE, recordingId = updated.id))
        return updated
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
            val failure = SttFailures.of(SttFailureType.MISSING_AUDIO, stringLookup())
            store.update(recording.id) {
                it.copy(state = VoiceRecordingState.FAILED, failure = failure.stored())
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

        jobs[started.id] = scope.launch {
            val outcome = try {
                transcriber(file)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Cancel deletes the recording and clears the card; a cancelled
                // job must not resurrect a failure pointing at a deleted file.
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            val text = outcome.getOrNull()
            if (outcome.isSuccess && !text.isNullOrBlank()) {
                store.update(started.id) {
                    it.copy(state = VoiceRecordingState.TRANSCRIBED, failure = null)
                }
                onResult?.invoke(Result.success(text))
                // Hand-off confirmed: the audio is no longer needed. Without a
                // listener the recording stays on disk (recoverable), never lost.
                if (onResult != null) store.delete(started.id)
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
                    failure = StoredFailure(SttFailureType.MISSING_AUDIO.name)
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

    /** The failure currently shown for [origin], if any. */
    fun failure(origin: VoiceOrigin): VoiceFailureUi? = _states.value[origin]?.failure

    fun state(origin: VoiceOrigin): VoiceInputUiState = _states.value[origin] ?: VoiceInputUiState()

    /**
     * Moves a pending failure to another surface. Used when a call ends with a
     * failed recording: the audio and its Retry/Cancel move to the chat rather
     * than being stranded behind a closed call window.
     */
    fun transfer(recordingId: String, target: VoiceOrigin) {
        val recording = store.load(recordingId) ?: return
        val updated = store.update(recordingId) { it.copy(origin = target) } ?: recording.copy(origin = target)
        clear(recording.origin)
        val failure = updated.failure
        if (failure != null) {
            setFailure(updated, SttFailures.fromStored(failure, stringLookup()))
        } else {
            setState(target, VoiceInputUiState(phase = VoiceInputPhase.IDLE, recordingId = updated.id))
        }
    }

    /** Records a failure that happened before any audio existed (mic refused, etc.). */
    fun failWithoutRecording(origin: VoiceOrigin, failure: SttFailure) {
        setFailure(origin = origin, message = failure.message, type = failure.type, recordingId = null)
    }

    fun fail(
        recording: VoiceRecording,
        failure: SttFailure,
        partial: String = recording.partialTranscript
    ) {
        val stored = store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = failure.stored(),
                partialTranscript = partial.ifBlank { it.partialTranscript }
            )
        } ?: recording.copy(
            state = VoiceRecordingState.FAILED,
            failure = failure.stored(),
            partialTranscript = partial
        )
        setFailure(stored, failure)
    }

    /** Discards the recording after a successful hand-off. */
    fun succeed(recording: VoiceRecording) {
        store.delete(recording.id)
        clear(recording.origin)
    }

    // ---- Internals ----

    private fun setFailure(recording: VoiceRecording, failure: SttFailure) {
        val file = store.audioFile(recording)
        val audioAvailable = recording.hasAudio && file.isFile && file.length() > 0
        setState(
            recording.origin,
            VoiceInputUiState(
                phase = VoiceInputPhase.FAILED,
                recordingId = recording.id,
                failure = VoiceFailureUi(
                    recordingId = recording.id,
                    origin = recording.origin,
                    message = if (recording.hasAudio) {
                        failure.message
                    } else {
                        "${failure.message}\n" + stringLookup()(com.gotcha.R.string.voice_error_no_audio)
                    },
                    detail = failure.detail,
                    partialTranscript = recording.partialTranscript,
                    canRetry = audioAvailable,
                    requiresReRecord = !recording.hasAudio,
                    attempts = recording.attempts,
                    createdAtMs = recording.createdAtMs
                )
            )
        )
    }

    private fun setFailure(
        origin: VoiceOrigin,
        message: String,
        type: SttFailureType,
        recordingId: String?
    ) {
        setState(
            origin,
            VoiceInputUiState(
                phase = VoiceInputPhase.FAILED,
                recordingId = recordingId,
                failure = VoiceFailureUi(
                    recordingId = recordingId.orEmpty(),
                    origin = origin,
                    message = message,
                    detail = type.name,
                    canRetry = false,
                    requiresReRecord = true
                )
            )
        )
    }

    private fun setState(origin: VoiceOrigin, state: VoiceInputUiState) {
        val updated = _states.value + (origin to state)
        _states.value = updated
        listeners.forEach { listener ->
            runCatching { listener(updated) }
                .onFailure { Log.w(TAG, "Voice state listener failed", it) }
        }
    }

    private fun clear(origin: VoiceOrigin) {
        setState(origin, VoiceInputUiState())
    }

    /** Builds the retry path from the sidecar's metadata, falling back to current settings. */
    private fun defaultTranscriber(recording: VoiceRecording): suspend (File) -> Result<String> = { file ->
        withContext(Dispatchers.IO) {
            val settings = settingsProvider()
            val baseUrl = settings.effectiveSttBaseUrl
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
                    AudioApi(baseUrl, settings.effectiveSttApiKey).transcribe(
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
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
