package com.gotcha.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.gotcha.R
import com.gotcha.i18n.Language
import com.gotcha.i18n.stringLookup
import com.gotcha.util.GotchaLog
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.resume

/** Result of a single hands-free listening turn ([SttEngine.listenOnceAndroid]). */
sealed class SttOutcome {
    data class Text(val text: String) : SttOutcome()
    data class Error(val code: Int, val partial: String = "") : SttOutcome() {
        /** True for silence/no-speech errors that a continuous loop should just retry. */
        val isBenign: Boolean
            get() = code == SpeechRecognizer.ERROR_NO_MATCH ||
                code == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
    }
}

/** What [SttEngine.stopRecording] found: the file is returned even when stop() threw. */
data class RecordingStop(
    val file: File?,
    val error: Throwable? = null,
    val durationMs: Long = 0L
) {
    /** True when there is audio on disk that can be transcribed or retried. */
    val hasAudio: Boolean get() = file != null && file.isFile && file.length() > 0
}

/** The end of a push-to-talk recognizer session: text, or why there is none. */
data class AndroidListenResult(
    val text: String,
    val failure: SttFailure? = null
)

/** A hands-free turn: its transcript, its failure, and whether audio landed on disk. */
data class ListenResult(
    val text: String = "",
    val failure: SttFailure? = null,
    val audioCaptured: Boolean = false
)

/** A VAD capture: whether anything was written, heard, or went wrong. */
private data class VadCapture(
    val speechDetected: Boolean,
    val wroteAudio: Boolean,
    val error: Throwable? = null
)

/**
 * Speech-to-Text engine supporting two providers.
 * Both use a push-to-talk pattern: startRecording() / stopRecording().
 *
 * - API provider: records audio via MediaRecorder, transcribes via API
 * - Android provider: uses SpeechRecognizer (live recognition)
 *
 * Recordings are written to a caller-supplied file, which is normally a
 * [VoiceRecordingStore] file: nothing here puts audio in the cache directory or
 * into an unbounded in-memory buffer. A failed transcription never deletes the
 * audio — the caller (and the user) decides when it is discarded.
 *
 * Android's `SpeechRecognizer` is the one exception: it consumes the microphone
 * itself and exposes no audio stream, so a recognizer session has no file to
 * keep. Those failures are surfaced with the partial text it did produce, and
 * the UI says plainly that the only way forward is to speak again.
 */
@Suppress("TooManyFunctions", "LargeClass")
class SttEngine(
    private val context: Context,
    apiBaseUrl: String = "",
    apiKey: String = "",
    private val onUnauthorized: (() -> Unit)? = null
) {
    // API STT state
    private var audioApi: AudioApi? = if (apiBaseUrl.isNotBlank()) {
        AudioApi(apiBaseUrl, apiKey, onUnauthorized = onUnauthorized)
    } else {
        null
    }
    private var currentRecorder: MediaRecorder? = null
    private var currentAudioFile: File? = null
    private var recordingStartedAt = 0L

    /** Set by [cancelListening] to abort an in-flight VAD (hands-free) recording. */
    @Volatile
    private var vadStopRequested = false

    // Audio muting state
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var isMutedForRestart = false

    // Android STT state
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentRecognizer: SpeechRecognizer? = null
    private var listenGate: CompletableDeferred<AndroidListenResult>? = null
    private var onceGate: CompletableDeferred<SttOutcome>? = null

    // Continuous push-to-talk state
    private var isContinuousListening = false
    private val continuousTranscript = StringBuilder()

    /** Latest partial result from the current recognizer segment (not yet finalized). */
    private var currentPartialResult = ""

    /** Consecutive recognizer errors in the current session, for the bounded retry. */
    private var consecutiveErrors = 0

    /** Language for the current/next Android recognizer session. */
    private var currentLanguage = Language.ENGLISH

    // Android Built-in recognizer choice; see [configureAndroid].
    private var androidService = ""
    private var androidOnDeviceOnly = false

    /**
     * Why the last Android listen failed in a way the user has to fix (no
     * on-device recognition, the language not available), or null. Callers
     * show it instead of a generic failure or "no speech".
     */
    @Volatile
    var androidFailure: SttFailure? = null
        private set

    /**
     * What the recognizer had transcribed when the session ended, partial
     * segment included. Non-blank even when the session failed, so a caller
     * can keep what the user already said instead of dropping it.
     */
    @Volatile
    var lastPartialTranscript: String = ""
        private set

    /** Why the session ended, when it ended badly; cleared when a new one starts. */
    @Volatile
    private var lastSessionFailure: SttFailure? = null

    /**
     * Push-to-talk keeps its recognizer between sessions; set when
     * [configureAndroid] changes the choice so the next session makes a new one.
     */
    @Volatile
    private var recognizerStale = false

    /** The language tag this push-to-talk session asks for, once known; see [listenWithInstalledTag]. */
    private var sessionTag: String? = null

    /** Told at once when this push-to-talk session fails for good; see [startAndroidListening]. */
    private var sessionFailure: ((SttFailure) -> Unit)? = null

    /** Choose Android Built-in's recognizer: [service] (blank = the phone's), or the on-device one. */
    fun configureAndroid(service: String, onDeviceOnly: Boolean) {
        if (service == androidService && onDeviceOnly == androidOnDeviceOnly) return
        androidService = service
        androidOnDeviceOnly = onDeviceOnly
        recognizerStale = true
    }

    /** The recognizer [configureAndroid] chose, or null when on-device recognition isn't there. Main thread only. */
    private fun createAndroidRecognizer(): SpeechRecognizer? =
        AndroidSpeechInfo.createRecognizer(context, androidService, androidOnDeviceOnly)

    private fun strings() = context.stringLookup()

    /**
     * Start [recognizer] on the variant of [language] it has installed, so a
     * phone whose offline English is Indian gets `en-IN` rather than the
     * `en-US` it can't recognise (#122). Asks once per push-to-talk session;
     * [start] runs on the main thread.
     */
    private fun listenWithInstalledTag(recognizer: SpeechRecognizer, language: Language, start: (String) -> Unit) {
        sessionTag?.let { return start(it) }
        AndroidSpeechInfo.installedTag(context, recognizer, language) { tag ->
            val chosen = tag ?: language.bcp47
            sessionTag = chosen
            start(chosen)
        }
    }

    /**
     * End push-to-talk on a failure no retry will fix and say why now, not when
     * the user next taps Stop: the mic would look like it was still listening.
     * Main thread only.
     */
    private fun failSession(failure: SttFailure) {
        isContinuousListening = false
        try {
            currentRecognizer?.destroy()
        } catch (_: Exception) {}
        currentRecognizer = null
        unmuteBeep()
        val text = buildFinalTranscript()
        lastSessionFailure = failure
        lastPartialTranscript = text
        listenGate?.complete(AndroidListenResult(text, failure))
        val notify = sessionFailure
        if (notify != null) {
            androidFailure = null
            notify(failure)
        } else {
            androidFailure = failure
        }
    }

    /** The models available from the API (empty if provider is Android). */
    var apiSttModels: List<AudioModel> = emptyList()
        private set

    /** Discover STT models from the API. Call after construction. */
    suspend fun refreshApiModels(): List<AudioModel> = withContext(Dispatchers.IO) {
        val api = audioApi ?: return@withContext emptyList<AudioModel>()
        val models = api.listAudioModels()
        apiSttModels = models.filter { it.category == ModelCategory.STT }
        apiSttModels
    }

    /** Set API config at runtime. */
    fun configureApi(baseUrl: String, apiKey: String) {
        audioApi = if (baseUrl.isNotBlank()) {
            AudioApi(baseUrl, apiKey, onUnauthorized = onUnauthorized)
        } else {
            null
        }
    }

    // ---- API STT (MediaRecorder + transcription) ----

    /**
     * Start recording audio for API-based STT into [target] (a durable store
     * file), or into a private file under `filesDir` when the caller has none.
     * Returns false when the microphone could not be opened.
     */
    fun startRecording(target: File? = null): Boolean {
        if (currentRecorder != null) return false
        val file = target ?: File(
            context.filesDir,
            "stt_recording_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.m4a"
        )
        return try {
            file.parentFile?.mkdirs()
            val recorder = MediaRecorder().apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioChannels(1)
                setAudioSamplingRate(16000)
                // Stop cleanly at the cap instead of letting a runaway recording
                // fill the disk; the file stays transcribable up to that point.
                setMaxFileSize(VoiceRecordingStore.MAX_RECORDING_BYTES)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            currentRecorder = recorder
            currentAudioFile = file
            recordingStartedAt = System.currentTimeMillis()
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the recorder", e)
            currentRecorder = null
            runCatching { currentAudioFile?.delete() }
            currentAudioFile = null
            false
        }
    }

    /**
     * Stop recording. The file is returned even when [MediaRecorder.stop] throws
     * (a very short or interrupted recording), because the bytes already on disk
     * are the user's audio — the caller decides whether to transcribe or keep them.
     */
    fun stopRecording(): RecordingStop {
        val file = currentAudioFile
        val duration = if (recordingStartedAt > 0) {
            System.currentTimeMillis() - recordingStartedAt
        } else {
            0L
        }
        val error = try {
            currentRecorder?.apply {
                stop()
                release()
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "Recorder stop failed; keeping what is on disk", e)
            runCatching { currentRecorder?.release() }
            e
        } finally {
            currentRecorder = null
            recordingStartedAt = 0L
        }
        return RecordingStop(file, error, duration)
    }

    /**
     * Transcribe audio using the API provider. The file is never deleted here:
     * a failure must leave the recording intact for Retry, and a success is
     * cleaned up by the caller once the transcript has been handed over.
     */
    suspend fun transcribeApi(
        audioFile: File,
        model: String,
        language: String = "",
        contentType: String = "audio/m4a"
    ): Result<String> = withContext(Dispatchers.IO) {
        val api = audioApi ?: return@withContext Result.failure(
            SttFailureException(SttFailures.of(SttFailureType.CONFIG, strings()))
        )
        api.transcribeCancellable(
            audioFile = audioFile,
            model = model,
            language = language,
            contentType = contentType
        )
    }

    /**
     * Listen for a single hands-free utterance and return its transcript.
     *
     * Unlike the push-to-talk path ([startAndroidListening] / [stopAndroidListeningResult]),
     * this ends on its own once the user has finished speaking:
     *
     * - Android provider: the platform's [SpeechRecognizer] endpoints on end of
     *   speech (with a best-effort silence hint of [silenceTimeoutMs]).
     * - API provider: raw PCM is captured via [AudioRecord], streamed straight
     *   into [targetWav] (never a memory buffer), and a local [SilenceDetector]
     *   stops the recording after [silenceTimeoutMs] of trailing silence.
     */
    suspend fun listenForUtterance(
        provider: AudioProvider,
        model: String,
        language: Language = Language.ENGLISH,
        silenceTimeoutMs: Long,
        targetWav: File? = null,
        onUploadStart: () -> Unit = {}
    ): ListenResult = when {
        provider == AudioProvider.ANDROID -> {
            when (val outcome = listenOnceAndroid(language, silenceTimeoutMs)) {
                is SttOutcome.Text ->
                    if (outcome.text.isNotBlank()) {
                        ListenResult(text = outcome.text)
                    } else {
                        ListenResult(failure = SttFailures.of(SttFailureType.NO_SPEECH, strings()))
                    }
                is SttOutcome.Error -> {
                    val failure = if (outcome.code == ERROR_CANCELLED) {
                        SttFailures.of(SttFailureType.CANCELLED, strings())
                    } else {
                        androidFailure ?: SttFailures.fromSpeechCode(outcome.code, strings())
                    }
                    ListenResult(
                        text = outcome.partial,
                        failure = failure
                    )
                }
            }
        }
        provider.isApiBased() -> withContext(Dispatchers.IO) {
            val wav = targetWav ?: File(
                context.filesDir,
                "stt_hands_free_${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}.wav"
            )
            val capture = recordPcmWithVad(silenceTimeoutMs, wav)
            when {
                capture.error != null -> {
                    // Keep the bytes we did capture; only a file with nothing in
                    // it is removed, and even then the failure is explained.
                    if (wav.isFile && wav.length() > WAV_HEADER_BYTES) {
                        ListenResult(
                            failure = SttFailures.fromThrowable(capture.error, strings()),
                            audioCaptured = capture.wroteAudio
                        )
                    } else {
                        runCatching { wav.delete() }
                        ListenResult(failure = SttFailures.fromThrowable(capture.error, strings()))
                    }
                }
                !capture.speechDetected -> {
                    // Silence, not speech: nothing to transcribe or keep.
                    runCatching { wav.delete() }
                    ListenResult(failure = SttFailures.of(SttFailureType.NO_SPEECH, strings()))
                }
                else -> {
                    onUploadStart()
                    transcribeApi(wav, model, language.iso639, contentType = "audio/wav").fold(
                        onSuccess = { text ->
                            if (text.isBlank()) {
                                ListenResult(
                                    failure = SttFailures.of(SttFailureType.EMPTY_TRANSCRIPT, strings()),
                                    audioCaptured = true
                                )
                            } else {
                                ListenResult(text = text, audioCaptured = true)
                            }
                        },
                        onFailure = { e ->
                            ListenResult(
                                failure = SttFailures.fromThrowable(e, strings()),
                                audioCaptured = true
                            )
                        }
                    )
                }
            }
        }
        else -> ListenResult(failure = SttFailures.of(SttFailureType.CONFIG, strings()))
    }

    /**
     * Records a hands-free turn straight into [target] (16 kHz mono PCM-16,
     * a WAV file), stopping after [silenceTimeoutMs] of trailing silence.
     * The PCM is appended to the file window by window, so a long turn uses a
     * fixed-size buffer rather than growing the heap.
     */
    @SuppressLint("MissingPermission")
    private fun recordPcmWithVad(silenceTimeoutMs: Long, target: File): VadCapture {
        val sampleRate = 16_000
        val windowShorts = 3_200 // 200 ms windows
        val minBuffer = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, windowShorts * 2)
            )
        } catch (e: Exception) {
            return VadCapture(speechDetected = false, wroteAudio = false, error = e)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return VadCapture(
                speechDetected = false,
                wroteAudio = false,
                error = IllegalStateException("Microphone unavailable")
            )
        }

        vadStopRequested = false
        val detector = SilenceDetector(silenceTimeoutMs)
        val shortBuf = ShortArray(windowShorts)
        val byteBuf = ByteArray(windowShorts * 2)
        val startMs = System.currentTimeMillis()
        var writer: WavFileWriter? = null
        var speech = false
        var failure: Throwable? = null
        try {
            target.parentFile?.mkdirs()
            writer = WavFileWriter(target, sampleRate)
            recorder.startRecording()
            while (!vadStopRequested) {
                val count = recorder.read(shortBuf, 0, shortBuf.size)
                if (count < 0) {
                    failure = IllegalStateException("Microphone read failed ($count)")
                    break
                }
                if (count == 0) continue
                for (i in 0 until count) {
                    val sample = shortBuf[i].toInt()
                    byteBuf[i * 2] = (sample and 0xFF).toByte()
                    byteBuf[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
                }
                writer.write(byteBuf, count * 2)
                val now = System.currentTimeMillis()
                val decision = detector.update(SilenceDetector.rmsDb(shortBuf, count), now)
                if (decision != SilenceDetector.Decision.CONTINUE ||
                    now - startMs > MAX_VAD_RECORDING_MS ||
                    writer.bytesWritten > VoiceRecordingStore.MAX_RECORDING_BYTES
                ) {
                    break
                }
            }
            speech = detector.speechDetected
        } catch (e: Exception) {
            // A permissions/security failure or recorder error must not look
            // like "no speech" without a trace.
            Log.w(TAG, "VAD recording failed", e)
            failure = e
        } finally {
            try {
                recorder.stop()
            } catch (_: Exception) {
                // Never started or already stopped.
            }
            recorder.release()
            runCatching { writer?.close() }
            vadStopRequested = false
        }
        return VadCapture(
            speechDetected = speech,
            wroteAudio = writer != null && target.exists() && target.length() > 0,
            error = failure
        )
    }

    // ---- Android STT (SpeechRecognizer) ----

    /**
     * Start Android SpeechRecognizer. User speaks, then calls stopAndroidListeningResult().
     * [onFailure] hears at once, on the main thread, when the session ends in a
     * way the user has to act on; without it the reason waits in [androidFailure].
     */
    fun startAndroidListening(
        language: Language = Language.ENGLISH,
        onFailure: ((SttFailure) -> Unit)? = null
    ): Boolean {
        if (isContinuousListening) return false
        androidFailure = null
        lastSessionFailure = null
        lastPartialTranscript = ""
        consecutiveErrors = 0
        sessionFailure = onFailure
        sessionTag = null
        if (androidOnDeviceOnly && !AndroidSpeechInfo.hasOnDeviceRecognition(context)) {
            androidFailure = SttFailure(
                type = SttFailureType.CONFIG,
                message = context.getString(R.string.stt_on_device_unavailable)
            )
            return false
        }
        currentLanguage = language
        listenGate = CompletableDeferred()
        isContinuousListening = true
        continuousTranscript.clear()
        currentPartialResult = ""

        muteBeep()
        mainHandler.post { startContinuousListeningCycle() }
        return true
    }

    private fun startContinuousListeningCycle() {
        if (!isContinuousListening) {
            // Fix race: if stop was called between cycles, complete the gate now
            listenGate?.complete(AndroidListenResult(buildFinalTranscript()))
            return
        }
        currentPartialResult = "" // Reset for new segment
        if (recognizerStale) {
            recognizerStale = false
            try {
                currentRecognizer?.destroy()
            } catch (_: Exception) {}
            currentRecognizer = null
        }
        var recognizer = currentRecognizer
        if (recognizer == null) {
            val newRec = createAndroidRecognizer()
            if (newRec == null) {
                failSession(
                    SttFailure(
                        type = SttFailureType.CONFIG,
                        message = context.getString(R.string.stt_on_device_unavailable)
                    )
                )
                return
            }
            currentRecognizer = newRec
            recognizer = newRec
            newRec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    GotchaLog.d(TAG) { "onReadyForSpeech" }
                }
                override fun onBeginningOfSpeech() { GotchaLog.d(TAG) { "onBeginningOfSpeech" } }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { GotchaLog.d(TAG) { "onEndOfSpeech" } }
                override fun onError(error: Int) {
                    GotchaLog.d(TAG) { "onError: $error" }
                    handleContinuousError(error)
                }
                override fun onResults(results: Bundle?) {
                    GotchaLog.d(TAG) { "onResults" }
                    consecutiveErrors = 0
                    appendFinal(results)
                    if (isContinuousListening) {
                        mainHandler.post { startContinuousListeningCycle() }
                    } else {
                        unmuteBeep()
                        listenGate?.complete(AndroidListenResult(buildFinalTranscript()))
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    GotchaLog.d(TAG) { "onPartialResults" }
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = matches?.firstOrNull() ?: ""
                    if (text.isNotBlank()) {
                        currentPartialResult = text
                    }
                }
                override fun onEvent(eventType: Int, params: Bundle?) { GotchaLog.d(TAG) { "onEvent: $eventType" } }

                override fun onSegmentResults(segmentResults: Bundle) {
                    GotchaLog.d(TAG) { "onSegmentResults" }
                    consecutiveErrors = 0
                    appendFinal(segmentResults)
                }

                override fun onEndOfSegmentedSession() {
                    GotchaLog.d(TAG) { "onEndOfSegmentedSession" }
                    if (isContinuousListening) {
                        mainHandler.post { startContinuousListeningCycle() }
                    } else {
                        unmuteBeep()
                        listenGate?.complete(AndroidListenResult(buildFinalTranscript()))
                    }
                }
            })
        }
        val active = recognizer ?: return
        listenWithInstalledTag(active, currentLanguage) { tag ->
            // Stopped, or replaced, while the recognizer was asked about its languages.
            if (isContinuousListening && currentRecognizer === active) startCycle(active, tag)
        }
    }

    /**
     * A recognizer error during push-to-talk. Bounded retries only: silence is
     * retried a couple of times, a transient recognizer error once, and anything
     * else ends the session with a message instead of restarting forever behind
     * an open microphone.
     */
    private fun handleContinuousError(error: Int) {
        if (!isContinuousListening) {
            // The user tapped Stop and the recognizer answered with an error:
            // that is the end of the session, not a new failure to report.
            val text = buildFinalTranscript()
            lastPartialTranscript = text
            unmuteBeep()
            listenGate?.complete(
                AndroidListenResult(
                    text = text,
                    failure = if (text.isBlank()) {
                        lastSessionFailure ?: SttFailures.fromSpeechCode(error, strings())
                    } else {
                        null
                    }
                )
            )
            return
        }
        AndroidSpeechInfo.fatalError(context, error, currentLanguage, androidOnDeviceOnly)?.let { message ->
            failSession(
                SttFailure(
                    type = SttFailureType.CONFIG,
                    message = message,
                    recognizerCode = error
                )
            )
            return
        }
        consecutiveErrors++
        val failure = SttFailures.fromSpeechCode(error, strings())
        val benign = failure.type == SttFailureType.NO_SPEECH || failure.type == SttFailureType.NO_MATCH
        val transient = failure.type == SttFailureType.SERVER || failure.type == SttFailureType.NETWORK ||
            failure.recognizerCode == SpeechRecognizer.ERROR_CLIENT ||
            failure.recognizerCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
        val retriesAllowed = when {
            benign -> MAX_BENIGN_RESTARTS
            transient -> MAX_TRANSIENT_RESTARTS
            else -> 0
        }
        if (consecutiveErrors > retriesAllowed) {
            // Keep whatever was already recognised: dropping the tail silently
            // is exactly the failure mode this path exists to avoid.
            failSession(
                if (benign && buildFinalTranscript().isBlank()) {
                    SttFailure(
                        type = SttFailureType.NO_SPEECH,
                        message = context.getString(R.string.voice_error_no_speech),
                        recognizerCode = error
                    )
                } else {
                    failure
                }
            )
            return
        }
        if (failure.type == SttFailureType.SERVER || failure.type == SttFailureType.NETWORK ||
            failure.recognizerCode == SpeechRecognizer.ERROR_CLIENT ||
            failure.recognizerCode == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
        ) {
            try {
                currentRecognizer?.destroy()
            } catch (_: Exception) {}
            currentRecognizer = null
        }
        mainHandler.post { startContinuousListeningCycle() }
    }

    private fun appendFinal(results: Bundle?) {
        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
        val text = matches?.firstOrNull() ?: ""
        if (text.isNotBlank()) {
            if (continuousTranscript.isNotEmpty()) continuousTranscript.append(" ")
            continuousTranscript.append(text)
        }
        currentPartialResult = "" // Final result supersedes partial
    }

    private fun startCycle(recognizer: SpeechRecognizer, tag: String) {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)

            // Prevent auto-stopping on pauses to mimic API-based continuous recording
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 20000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 20000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 20000L)
            putExtra("android.speech.extra.DICTATION_MODE", true)
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, true)
            }
        }
        try {
            muteBeep()
            recognizer.startListening(intent)
        } catch (e: Exception) {
            // A recognizer that refuses to start used to leave the mic "open"
            // with no error anywhere. End the session with the reason.
            failSession(
                SttFailure(
                    type = SttFailureType.CONFIG,
                    message = context.getString(
                        R.string.voice_error_recognizer_start,
                        e.message ?: e.javaClass.simpleName
                    ),
                    detail = e.message
                )
            )
        }
    }

    /** Stop Android SpeechRecognizer and return the recognized text. */
    suspend fun stopAndroidListening(): String = stopAndroidListeningResult().text

    /**
     * Stop Android SpeechRecognizer and return the transcript plus why there is
     * none. Waits [STOP_TIMEOUT_MS] for the recognizer's final result so the
     * tail of a sentence isn't lost, and keeps the partial transcript when the
     * recognizer never answers.
     */
    suspend fun stopAndroidListeningResult(): AndroidListenResult {
        isContinuousListening = false
        val rec = currentRecognizer
        val gate = listenGate
        if (rec == null) {
            val text = buildFinalTranscript()
            lastPartialTranscript = text
            unmuteBeep()
            listenGate = null
            val failure = if (text.isBlank()) {
                lastSessionFailure ?: SttFailures.of(SttFailureType.NO_SPEECH, strings())
            } else {
                null
            }
            return AndroidListenResult(text, failure)
        }
        val bestEffort = try {
            rec.stopListening()
            null
        } catch (e: Exception) {
            Log.w(TAG, "Recognizer stop failed", e)
            e
        }
        val awaited = kotlinx.coroutines.withTimeoutOrNull(STOP_TIMEOUT_MS) {
            gate?.await()
        }
        if (awaited != null) {
            unmuteBeep()
            listenGate = null
            mainHandler.post {
                try {
                    currentRecognizer?.destroy()
                } catch (_: Exception) {}
                currentRecognizer = null
            }
            return awaited
        }
        // Timed out — keep what was recognised, then force cleanup.
        val text = buildFinalTranscript()
        lastPartialTranscript = text
        mainHandler.post {
            unmuteBeep()
            try {
                currentRecognizer?.cancel()
                currentRecognizer?.destroy()
            } catch (_: Exception) {}
            currentRecognizer = null
        }
        listenGate?.complete(AndroidListenResult(text))
        listenGate = null
        val failure = when {
            text.isNotBlank() -> null
            bestEffort != null -> SttFailures.fromThrowable(bestEffort, strings())
            else -> SttFailures.of(SttFailureType.TIMEOUT, strings())
        }
        return AndroidListenResult(text, failure)
    }

    /**
     * Build the final transcript by appending the current in-flight partial
     * result (if any) to the accumulated finalized segments.
     */
    private fun buildFinalTranscript(): String {
        val base = continuousTranscript.toString()
        val partial = currentPartialResult
        currentPartialResult = ""
        if (partial.isBlank()) return base
        return if (base.isNotBlank()) "$base $partial" else partial
    }

    /**
     * Listen for a single utterance hands-free: the recognizer endpoints on
     * its own (no stop call needed) and this returns the transcript, the
     * partial it managed to recognise, or the [SpeechRecognizer] error code.
     */
    suspend fun listenOnceAndroid(
        language: Language = Language.ENGLISH,
        silenceTimeoutMs: Long = 2000L
    ): SttOutcome {
        if (currentRecognizer != null || onceGate != null) {
            return SttOutcome.Error(SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
        }
        val gate = CompletableDeferred<SttOutcome>()
        onceGate = gate
        androidFailure = null
        var partial = ""
        // SpeechRecognizer must be created and driven from the main thread.
        withContext(Dispatchers.Main) {
            try {
                val recognizer = createAndroidRecognizer()
                if (recognizer == null) {
                    androidFailure = SttFailure(
                        type = SttFailureType.CONFIG,
                        message = context.getString(R.string.stt_on_device_unavailable)
                    )
                    gate.complete(SttOutcome.Error(SpeechRecognizer.ERROR_CLIENT))
                    return@withContext
                }
                muteBeep()
                currentRecognizer = recognizer
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        unmuteBeep()
                        AndroidSpeechInfo.fatalError(context, error, language, androidOnDeviceOnly)
                            ?.let {
                                androidFailure = SttFailure(
                                    type = SttFailureType.CONFIG,
                                    message = it,
                                    recognizerCode = error
                                )
                            }
                        gate.complete(SttOutcome.Error(error, partial))
                        currentRecognizer?.destroy()
                        currentRecognizer = null
                    }
                    override fun onResults(results: Bundle?) {
                        unmuteBeep()
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull().orEmpty()
                        gate.complete(SttOutcome.Text(text.ifBlank { partial }))
                        currentRecognizer?.destroy()
                        currentRecognizer = null
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull() ?: ""
                        if (text.isNotBlank()) partial = text
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onSegmentResults(segmentResults: Bundle) {}
                    override fun onEndOfSegmentedSession() {}
                })
                val tag = suspendCancellableCoroutine { cont ->
                    AndroidSpeechInfo.installedTag(context, recognizer, language) { if (cont.isActive) cont.resume(it) }
                } ?: language.bcp47
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
                    // Best-effort end-of-speech hint; the platform may ignore it.
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceTimeoutMs)
                }
                recognizer.startListening(intent)
            } catch (e: Exception) {
                unmuteBeep()
                androidFailure = SttFailure(
                    type = SttFailureType.CONFIG,
                    message = context.getString(
                        R.string.voice_error_recognizer_start,
                        e.message ?: e.javaClass.simpleName
                    ),
                    detail = e.message
                )
                gate.complete(SttOutcome.Error(SpeechRecognizer.ERROR_CLIENT, partial))
                currentRecognizer = null
            }
        }
        return try {
            gate.await()
        } finally {
            onceGate = null
        }
    }

    // ---- Provider-agnostic PTT ----

    /**
     * Start listening with the current provider. Returns false on failure.
     * [onAndroidFailure] is passed to [startAndroidListening].
     */
    fun startListening(
        provider: AudioProvider,
        language: Language = Language.ENGLISH,
        onAndroidFailure: ((SttFailure) -> Unit)? = null,
        target: File? = null
    ): Boolean {
        return when {
            provider == AudioProvider.ANDROID -> startAndroidListening(language, onAndroidFailure)
            provider.isApiBased() -> startRecording(target)
            else -> false
        }
    }

    /**
     * Stop recording/listening and transcribe audio using [provider] and [model].
     * For API: stops the recorder, transcribes, and returns the text or a
     * classified failure. The audio file is kept on failure so it can be retried.
     *
     * Prefer [VoiceInputController], which keeps the recording in the durable
     * store and exposes Retry/Cancel; this remains for callers that only need
     * a one-shot transcript.
     */
    suspend fun stopListeningAndTranscribe(
        provider: AudioProvider,
        model: String,
        language: String = ""
    ): Result<String> {
        return when {
            provider == AudioProvider.ANDROID -> {
                val result = stopAndroidListeningResult()
                lastPartialTranscript = result.text
                if (result.text.isBlank()) {
                    val failure = result.failure ?: SttFailures.of(SttFailureType.NO_SPEECH, strings())
                    Result.failure(SttFailureException(failure))
                } else {
                    Result.success(result.text)
                }
            }
            provider.isApiBased() -> {
                val stop = stopRecording()
                val file = stop.file
                if (file == null || !file.isFile) {
                    return Result.failure(
                        SttFailureException(SttFailures.of(SttFailureType.AUDIO, strings(), stop.error?.message))
                    )
                }
                if (file.length() == 0L) {
                    return Result.failure(
                        SttFailureException(
                            SttFailures.of(
                                SttFailureType.EMPTY_AUDIO,
                                strings(),
                                stop.error?.message ?: "zero-byte recording"
                            )
                        )
                    )
                }
                transcribeApi(file, model, language)
            }
            else -> Result.failure(SttFailureException(SttFailures.of(SttFailureType.CONFIG, strings())))
        }
    }

    /**
     * Abort an active listen (pause/end of a call). Handles both providers.
     * Safe to call from any thread.
     *
     * [discardRecording] must be true only for an explicit user Cancel: the
     * API file is deleted. Any other surface shutdown (ending a call, closing
     * the ball panel, interrupting the agent) must pass false and settle the
     * capture through [VoiceInputController], so one surface can never delete
     * audio another surface is still responsible for.
     */
    fun cancelListening(provider: AudioProvider, discardRecording: Boolean = false) {
        when {
            provider == AudioProvider.ANDROID -> {
                isContinuousListening = false
                currentPartialResult = ""
                onceGate?.complete(SttOutcome.Error(ERROR_CANCELLED))
                listenGate?.complete(AndroidListenResult(lastPartialTranscript))
                listenGate = null
                mainHandler.post {
                    unmuteBeep()
                    try {
                        currentRecognizer?.cancel()
                        currentRecognizer?.destroy()
                    } catch (_: Exception) { }
                    currentRecognizer = null
                }
            }
            provider.isApiBased() -> {
                vadStopRequested = true
                try {
                    currentRecorder?.apply {
                        stop()
                        release()
                    }
                } catch (_: Exception) { }
                currentRecorder = null
                val file = currentAudioFile
                currentAudioFile = null
                if (discardRecording) runCatching { file?.delete() }
            }
            else -> {}
        }
    }

    private fun muteBeep() {
        if (!isMutedForRestart) {
            try {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
            } catch (_: Exception) {}
            isMutedForRestart = true
        }
    }

    private fun unmuteBeep() {
        if (isMutedForRestart) {
            try {
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                audioManager.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0)
            } catch (_: Exception) {}
            isMutedForRestart = false
        }
    }

    companion object {
        private const val TAG = "SttEngine"

        /** Synthetic error code: listening was cancelled by pause/end, not by the recognizer. */
        const val ERROR_CANCELLED = -100

        /** Hard cap on a single hands-free VAD turn, now that it streams to a file. */
        private const val MAX_VAD_RECORDING_MS = 10 * 60_000L

        /**
         * How long a stop waits for the recognizer's final result. The old 3 s
         * cut long sentences off mid-word; the recognizer normally answers in
         * well under a second, and a dead one is still cut off here.
         */
        private const val STOP_TIMEOUT_MS = 8000L

        /** Silence is normal in a continuous session; allow a few quiet segments. */
        private const val MAX_BENIGN_RESTARTS = 3

        /** A transient recognizer error gets one fresh recognizer before we give up. */
        private const val MAX_TRANSIENT_RESTARTS = 1

        private const val WAV_HEADER_BYTES = 44L

        /**
         * True when [error] is the benign "the user stayed quiet" outcome rather
         * than a real STT failure (network, permissions, recognizer busy, ...).
         * A hands-free listen loop must treat silence as a quiet retry signal and
         * surface genuine failures to the user instead of silently dying.
         */
        fun isBenignSttError(error: Throwable?): Boolean {
            if (error == null) return true
            if (error is SttFailureException) {
                return error.failure.type == SttFailureType.NO_SPEECH ||
                    error.failure.type == SttFailureType.NO_MATCH
            }
            val message = error.message ?: return false
            if (message == NO_SPEECH_DETECTED) return true
            val code = message.removePrefix(SPEECH_FAILED_PREFIX).toIntOrNull()
            return code != null && SttOutcome.Error(code).isBenign
        }

        private const val NO_SPEECH_DETECTED = "No speech detected"
        private const val SPEECH_FAILED_PREFIX = "Speech recognition failed: "
    }
}

/**
 * Writes a WAV file incrementally: a 44-byte header placeholder first, then PCM
 * as it arrives, then repairs the header on [close]. Keeps long hands-free turns
 * off the heap entirely.
 */
internal class WavFileWriter(file: File, private val sampleRate: Int) : AutoCloseable {
    private val randomAccess = RandomAccessFile(file, "rw")
    private var dataBytes = 0L

    val bytesWritten: Long get() = dataBytes

    init {
        randomAccess.setLength(0)
        randomAccess.write(ByteArray(HEADER_BYTES))
    }

    fun write(pcm: ByteArray, length: Int) {
        if (length <= 0) return
        randomAccess.write(pcm, 0, length)
        dataBytes += length
    }

    override fun close() {
        try {
            val header = ByteArray(HEADER_BYTES)
            header[0] = 'R'.code.toByte()
            header[1] = 'I'.code.toByte()
            header[2] = 'F'.code.toByte()
            header[3] = 'F'.code.toByte()
            writeIntLittleEndian(header, 4, (36 + dataBytes).toInt())
            header[8] = 'W'.code.toByte()
            header[9] = 'A'.code.toByte()
            header[10] = 'V'.code.toByte()
            header[11] = 'E'.code.toByte()
            header[12] = 'f'.code.toByte()
            header[13] = 'm'.code.toByte()
            header[14] = 't'.code.toByte()
            header[15] = ' '.code.toByte()
            writeIntLittleEndian(header, 16, 16)
            writeShortLittleEndian(header, 20, 1)
            writeShortLittleEndian(header, 22, 1)
            writeIntLittleEndian(header, 24, sampleRate)
            writeIntLittleEndian(header, 28, sampleRate * 2)
            writeShortLittleEndian(header, 32, 2)
            writeShortLittleEndian(header, 34, 16)
            header[36] = 'd'.code.toByte()
            header[37] = 'a'.code.toByte()
            header[38] = 't'.code.toByte()
            header[39] = 'a'.code.toByte()
            writeIntLittleEndian(header, 40, dataBytes.toInt())
            randomAccess.seek(0)
            randomAccess.write(header)
        } finally {
            runCatching { randomAccess.close() }
        }
    }

    companion object {
        const val HEADER_BYTES = 44
    }
}

private fun writeIntLittleEndian(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value and 0xFF).toByte()
    bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
    bytes[offset + 2] = ((value shr 16) and 0xFF).toByte()
    bytes[offset + 3] = ((value shr 24) and 0xFF).toByte()
}

private fun writeShortLittleEndian(bytes: ByteArray, offset: Int, value: Int) {
    bytes[offset] = (value and 0xFF).toByte()
    bytes[offset + 1] = ((value shr 8) and 0xFF).toByte()
}
