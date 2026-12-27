package com.gotcha.audio

import android.speech.SpeechRecognizer
import com.gotcha.R
import com.gotcha.i18n.StringLookup
import com.gotcha.util.HumanReadableError
import kotlinx.serialization.Serializable
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a transcription or a microphone session failed, in the categories the UI
 * has to explain differently. [retryable] is a hint only: a saved recording can
 * always be retried by the user once they have changed a setting, and the UI
 * offers Retry whenever the audio still exists.
 */
enum class SttFailureType {
    /** No connection, DNS failure, or a refused connection. */
    NETWORK,

    /** The request (or the recognizer) timed out. */
    TIMEOUT,

    /** The transcription server errored. */
    SERVER,

    /** Rate limited or over quota. */
    RATE_LIMITED,

    /** Missing or rejected credentials — the user has to sign in / fix the key. */
    AUTH,

    /** Microphone permission missing or revoked mid-session. */
    PERMISSION,

    /** Provider, model or language not configured, or the recognizer refused. */
    CONFIG,

    /** The recording is bigger than the transcription endpoint accepts. */
    TOO_LARGE,

    /** Not enough free space to write the recording. */
    STORAGE,

    /** The user stayed quiet. */
    NO_SPEECH,

    /** Speech was heard but not recognised as words. */
    NO_MATCH,

    /** The scorer returned no text for audio that had speech. */
    EMPTY_TRANSCRIPT,

    /** The microphone or the recorder failed while recording. */
    AUDIO,

    /** The recording file exists but is empty (zero bytes); only a re-record can help. */
    EMPTY_AUDIO,

    /** The saved audio vanished or was never written; only a re-record can help. */
    MISSING_AUDIO,

    /** Listening was cancelled by the app (pause, end of call). */
    CANCELLED,

    /**
     * The app stopped before it could finish handling the recording: a call
     * ended, or the screen that owned the mic went away. The audio (and any
     * partial transcript) is kept and can be retried.
     */
    INTERRUPTED,

    UNKNOWN;

    val retryable: Boolean
        get() = when (this) {
            NETWORK, TIMEOUT, SERVER, RATE_LIMITED, AUDIO, UNKNOWN,
            NO_SPEECH, NO_MATCH, EMPTY_TRANSCRIPT, INTERRUPTED -> true
            AUTH, PERMISSION, CONFIG, TOO_LARGE, STORAGE, EMPTY_AUDIO, MISSING_AUDIO, CANCELLED -> false
        }
}

/**
 * A classified transcription failure plus the sentence to show the user.
 *
 * [detail] is the technical text (HTTP body, exception message, recognizer
 * code) kept for logs and diagnostics; it is never the primary message.
 */
data class SttFailure(
    val type: SttFailureType,
    val message: String,
    val detail: String? = null,
    val recognizerCode: Int? = null,
    val httpCode: Int? = null,
    val retryable: Boolean = type.retryable
) {
    /**
     * The on-disk form. No user-facing text is stored: [provider], [type] and
     * the codes are enough to rebuild the same sentence in any language.
     *
     * [provider] is the recording's provider name, so a recovered API failure
     * is never described with the phone recognizer's wording.
     */
    fun stored(provider: String = ""): StoredFailure = StoredFailure(
        type = type.name,
        detail = detail,
        recognizerCode = recognizerCode,
        httpCode = httpCode,
        provider = provider
    )
}

/** Sidecar form of [SttFailure]: no user-facing text, so it re-renders per locale. */
@Serializable
data class StoredFailure(
    val type: String = SttFailureType.UNKNOWN.name,
    val detail: String? = null,
    val recognizerCode: Int? = null,
    val httpCode: Int? = null,
    /**
     * Provider that produced the failure ("API", "SAMOSA_AI", "ANDROID").
     * Empty in sidecars written before this field existed; readers must keep
     * working without it.
     */
    val provider: String = ""
) {
    /** [provider] as an enum, or null when the sidecar predates it / is corrupt. */
    val providerType: AudioProvider?
        get() = runCatching { AudioProvider.valueOf(provider) }.getOrNull()
}

/** A [SttFailure] carried through a `Result<String>` without losing its classification. */
class SttFailureException(val failure: SttFailure) : IOException(failure.message)

/** Classifies exceptions, HTTP statuses and recognizer codes into [SttFailure]s. */
object SttFailures {

    private val HTTP_CODE = Regex("""HTTP\s+(\d{3})""")

    /** The message for a failure whose only known thing is its type. */
    fun messageFor(type: SttFailureType, strings: StringLookup): String = when (type) {
        SttFailureType.NETWORK -> strings(R.string.error_network_connection_error_during_speech)
        SttFailureType.TIMEOUT -> strings(R.string.voice_error_timeout)
        SttFailureType.SERVER -> strings(R.string.error_device_speech_recognition_server_error)
        SttFailureType.RATE_LIMITED -> strings(R.string.error_too_many_speech_recognition_requests)
        SttFailureType.AUTH -> strings(R.string.error_authentication_failed_http_401_please)
        SttFailureType.PERMISSION -> strings(R.string.error_microphone_permission_is_required_for)
        SttFailureType.CONFIG -> strings(R.string.voice_error_config)
        SttFailureType.TOO_LARGE -> strings(R.string.voice_error_too_large)
        SttFailureType.STORAGE -> strings(R.string.voice_error_storage)
        SttFailureType.NO_SPEECH -> strings(R.string.voice_error_no_speech)
        SttFailureType.NO_MATCH -> strings(R.string.error_could_not_understand_speech_please)
        SttFailureType.EMPTY_TRANSCRIPT -> strings(R.string.voice_error_empty_transcript)
        SttFailureType.AUDIO -> strings(R.string.error_microphone_hardware_error_ensure_your)
        SttFailureType.EMPTY_AUDIO -> strings(R.string.voice_error_empty_recording)
        SttFailureType.MISSING_AUDIO -> strings(R.string.voice_error_missing_audio)
        SttFailureType.CANCELLED -> strings(R.string.voice_error_cancelled)
        SttFailureType.INTERRUPTED -> strings(R.string.voice_error_interrupted)
        SttFailureType.UNKNOWN -> strings(R.string.voice_error_unknown)
    }

    fun of(type: SttFailureType, strings: StringLookup, detail: String? = null): SttFailure =
        SttFailure(type = type, message = messageFor(type, strings), detail = detail)

    /**
     * Classifies a recorder stop that produced no usable audio. A zero-byte file
     * or a clean stop with no file becomes [SttFailureType.EMPTY_AUDIO]; a stop
     * that threw with no file stays [SttFailureType.AUDIO] for diagnostics.
     */
    fun fromEmptyStop(stop: RecordingStop, strings: StringLookup): SttFailure {
        val file = stop.file
        val isZeroByte = file != null && file.isFile && file.length() == 0L
        val type = if (isZeroByte || stop.error == null) SttFailureType.EMPTY_AUDIO else SttFailureType.AUDIO
        val detail = stop.error?.message ?: if (isZeroByte) "zero-byte recording" else "no audio captured"
        return of(type, strings, detail)
    }

    /**
     * Single concise user-facing line for sticky voice failure cards.
     * Diagnostic details stay in [SttFailure.message], [SttFailure.detail], and logs.
     */
    @Suppress("CyclomaticComplexMethod")
    fun cardMessage(
        failure: SttFailure,
        audioAvailable: Boolean,
        recordingHasAudio: Boolean,
        fileExists: Boolean,
        strings: StringLookup
    ): String = when (failure.type) {
        SttFailureType.EMPTY_AUDIO -> strings(R.string.voice_error_empty_recording)
        SttFailureType.MISSING_AUDIO -> strings(R.string.voice_error_missing_audio)
        SttFailureType.EMPTY_TRANSCRIPT -> strings(R.string.voice_error_empty_transcript)
        SttFailureType.NO_SPEECH, SttFailureType.NO_MATCH -> strings(R.string.voice_error_no_speech)
        SttFailureType.STORAGE -> strings(R.string.voice_error_storage)
        SttFailureType.PERMISSION -> strings(R.string.voice_error_permission)
        SttFailureType.CONFIG -> strings(R.string.voice_error_config)
        SttFailureType.TOO_LARGE -> strings(R.string.voice_error_too_large)
        SttFailureType.AUDIO -> strings(R.string.voice_error_audio)
        else -> when {
            recordingHasAudio && !audioAvailable && fileExists -> strings(R.string.voice_error_empty_recording)
            recordingHasAudio && !audioAvailable -> strings(R.string.voice_error_missing_audio)
            audioAvailable -> strings(R.string.voice_error_retry_or_cancel)
            else -> strings(R.string.voice_error_try_again_or_cancel)
        }
    }

    /**
     * Rebuilds a stored failure in the current display language.
     *
     * The message is rebuilt from the most specific thing the sidecar knows,
     * in the same order the live path built it:
     *
     * - an HTTP status re-renders the endpoint sentence ("Server error (HTTP
     *   500)…"), never the device-recognizer one;
     * - an API-provider server failure without a status still gets the API
     *   wording rather than "Device speech recognition server error";
     * - everything else (including every device recognizer failure) keeps the
     *   type-based sentence it always had.
     *
     * Sidecars written before the provider field existed use the HTTP status
     * alone, which is exactly what the reported after-relaunch bug needed.
     */
    fun fromStored(stored: StoredFailure, strings: StringLookup): SttFailure {
        val type = runCatching { SttFailureType.valueOf(stored.type) }.getOrDefault(SttFailureType.UNKNOWN)
        val httpCode = stored.httpCode
        val message = when {
            httpCode != null -> HumanReadableError.fromHttpCode(httpCode, stored.detail, strings)
            type == SttFailureType.SERVER && stored.providerType?.isApiBased() == true ->
                strings(R.string.voice_error_server)
            else -> messageFor(type, strings)
        }
        return SttFailure(
            type = type,
            message = message,
            detail = stored.detail,
            recognizerCode = stored.recognizerCode,
            httpCode = httpCode
        )
    }

    /** Classifies an Android [SpeechRecognizer] error code. */
    fun fromSpeechCode(code: Int, strings: StringLookup): SttFailure {
        val type = when (code) {
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> SttFailureType.TIMEOUT
            SpeechRecognizer.ERROR_NETWORK -> SttFailureType.NETWORK
            SpeechRecognizer.ERROR_AUDIO -> SttFailureType.AUDIO
            SpeechRecognizer.ERROR_SERVER -> SttFailureType.SERVER
            SpeechRecognizer.ERROR_CLIENT -> SttFailureType.CONFIG
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> SttFailureType.NO_SPEECH
            SpeechRecognizer.ERROR_NO_MATCH -> SttFailureType.NO_MATCH
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> SttFailureType.UNKNOWN
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> SttFailureType.PERMISSION
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> SttFailureType.RATE_LIMITED
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> SttFailureType.SERVER
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> SttFailureType.CONFIG
            SttEngine.ERROR_CANCELLED -> SttFailureType.CANCELLED
            else -> SttFailureType.UNKNOWN
        }
        return SttFailure(
            type = type,
            message = HumanReadableError.fromSpeechRecognizerCode(code, strings),
            recognizerCode = code
        )
    }

    /** Classifies an HTTP status the transcription endpoint returned. */
    fun fromHttpCode(code: Int, body: String?, strings: StringLookup): SttFailure {
        val type = when (code) {
            401, 403 -> SttFailureType.AUTH
            402 -> SttFailureType.AUTH
            408, 504 -> SttFailureType.TIMEOUT
            413, 422 -> SttFailureType.TOO_LARGE
            429 -> SttFailureType.RATE_LIMITED
            in 500..599 -> SttFailureType.SERVER
            in 400..499 -> SttFailureType.CONFIG
            else -> SttFailureType.UNKNOWN
        }
        return SttFailure(
            type = type,
            message = HumanReadableError.fromHttpCode(code, body, strings),
            detail = body?.take(300),
            httpCode = code
        )
    }

    /** Classifies anything thrown by a recorder, the recognizer, or the API client. */
    @Suppress("CyclomaticComplexMethod", "ReturnCount")
    fun fromThrowable(error: Throwable?, strings: StringLookup): SttFailure {
        if (error == null) return of(SttFailureType.UNKNOWN, strings)
        if (error is kotlinx.coroutines.CancellationException) {
            return of(SttFailureType.CANCELLED, strings, error.message)
        }
        if (error is SttFailureException) return error.failure
        if (error is AudioHttpException) return fromHttpCode(error.code, error.body, strings)
        if (error is AudioTooLargeException) {
            return SttFailure(
                type = SttFailureType.TOO_LARGE,
                message = strings(R.string.voice_error_too_large),
                detail = error.message
            )
        }
        if (error is AudioFileException) return of(error.type, strings, error.message)
        if (error is SocketTimeoutException) {
            return of(SttFailureType.TIMEOUT, strings, error.message)
        }
        if (error is UnknownHostException || error is ConnectException) {
            return SttFailure(
                type = SttFailureType.NETWORK,
                message = HumanReadableError.format(error, strings),
                detail = error.message
            )
        }
        if (error is FileNotFoundException) {
            return of(SttFailureType.MISSING_AUDIO, strings, error.message)
        }
        if (error is SecurityException) {
            return SttFailure(
                type = SttFailureType.PERMISSION,
                message = HumanReadableError.format(error, strings),
                detail = error.message
            )
        }
        val message = error.message.orEmpty()
        HTTP_CODE.find(message)?.groupValues?.get(1)?.toIntOrNull()?.let { code ->
            return fromHttpCode(code, message, strings)
        }
        if (message.equals(NO_SPEECH_DETECTED, ignoreCase = true)) {
            return of(SttFailureType.NO_SPEECH, strings)
        }
        if (message.contains("not configured", ignoreCase = true) ||
            message.contains("No STT", ignoreCase = true)
        ) {
            return of(SttFailureType.CONFIG, strings, message)
        }
        if (error is AudioHttpException) return fromHttpCode(error.code, error.body, strings)
        if (error is IOException) {
            return SttFailure(
                type = SttFailureType.NETWORK,
                message = HumanReadableError.format(error, strings),
                detail = message
            )
        }
        return SttFailure(
            type = SttFailureType.UNKNOWN,
            message = if (message.isBlank()) {
                strings(R.string.voice_error_unknown)
            } else {
                strings(R.string.voice_error_with_detail, message.take(160))
            },
            detail = message
        )
    }

    /** The canonical "the user didn't speak" text shared with [SttEngine]. */
    private const val NO_SPEECH_DETECTED = "No speech detected"
}
