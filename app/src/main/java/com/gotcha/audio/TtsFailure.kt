package com.gotcha.audio

import android.speech.tts.TextToSpeech
import com.gotcha.R
import com.gotcha.i18n.Language
import com.gotcha.i18n.StringLookup
import com.gotcha.ui.nameRes
import com.gotcha.util.HumanReadableError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a text-to-speech attempt failed, categorized so every UI surface can show
 * a specific, actionable explanation instead of silence or a false success.
 */
enum class TtsFailureType {
    /** TTS provider is set to [AudioProvider.NONE]. */
    DISABLED,

    /** Incomplete or invalid provider configuration (missing URL, invalid URL, missing model). */
    CONFIG,

    /** Android TTS engine has no installed voice data for the requested [Language]. */
    VOICE_MISSING,

    /** Missing/rejected auth (Samosa AI sign-in, API key, or out of credits). */
    AUTH,

    /** Offline, DNS error, refused connection, or transport I/O failure. */
    NETWORK,

    /** HTTP timeout, engine bind/init timeout, or utterance/playback callback timeout. */
    TIMEOUT,

    /** Rate limit or quota exceeded (HTTP 429). */
    RATE_LIMITED,

    /** Remote speech server error (HTTP 5xx). */
    SERVER,

    /** Input sanitized down to nothing readable (e.g. only code fences or emoji). */
    EMPTY_TEXT,

    /** Empty, malformed, truncated, or unsupported audio bytes returned by the API. */
    INVALID_AUDIO,

    /** AudioTrack build/write/play/release error, audio focus failure, or Android output error. */
    PLAYBACK,

    /** Android TextToSpeech engine failed to initialize or could not be queried. */
    ENGINE_INIT,

    /** Security/permission error during synthesis or playback. */
    PERMISSION,

    UNKNOWN;

    val retryable: Boolean
        get() = when (this) {
            NETWORK, TIMEOUT, RATE_LIMITED, SERVER, PLAYBACK, ENGINE_INIT, UNKNOWN -> true
            DISABLED, CONFIG, VOICE_MISSING, AUTH, EMPTY_TEXT, INVALID_AUDIO, PERMISSION -> false
        }

    val openSettingsSuggested: Boolean
        get() = when (this) {
            DISABLED, CONFIG, VOICE_MISSING, AUTH, ENGINE_INIT, PERMISSION -> true
            else -> false
        }
}

/**
 * A classified TTS failure with a user-understandable localized [message].
 *
 * [detail] holds technical diagnostics (codes, sanitized exception text) for
 * logs/tests without leaking raw server payloads into primary UI text.
 */
data class TtsFailure(
    val type: TtsFailureType,
    val message: String,
    val detail: String? = null,
    val ttsCode: Int? = null,
    val httpCode: Int? = null,
    val missingLanguage: Language? = null,
    val provider: AudioProvider? = null,
    val retryable: Boolean = type.retryable
)

/** Outcome of a single TTS request. User/stop/preemption produces [Cancelled], never an error. */
sealed class TtsResult {
    data class Success(val fallbackNotice: String? = null) : TtsResult()
    data object Cancelled : TtsResult()
    data class Failure(val failure: TtsFailure) : TtsResult()

    val isSuccess: Boolean get() = this is Success
    val isCancelled: Boolean get() = this is Cancelled
    val failureOrNull: TtsFailure? get() = (this as? Failure)?.failure
}

/** Outcome of the Settings "Test voice" button. */
sealed class VoiceTestResult {
    data class Success(val fallbackNotice: String? = null) : VoiceTestResult()
    data object Cancelled : VoiceTestResult()
    data class Failure(val failure: TtsFailure) : VoiceTestResult()
}

/** UI state for an inline/sticky TTS failure card with optional Retry and Voice settings actions. */
data class TtsFailureUi(
    val message: String,
    val text: String,
    val type: TtsFailureType,
    val canRetry: Boolean = type != TtsFailureType.EMPTY_TEXT && text.isNotBlank(),
    val showSettings: Boolean = type.openSettingsSuggested,
    val missingLanguage: Language? = null,
    val sessionId: String? = null,
    val attemptId: Long = 0L
)

/** Carries a structured [TtsFailure] through `Result<T>` without losing its category. */
class TtsFailureException(val failure: TtsFailure) : IOException(failure.message)

/** Classifies Android TTS codes, HTTP responses, audio validation errors, and exceptions into [TtsFailure]. */
object TtsFailures {

    private val HTTP_CODE = Regex("""HTTP\s+(\d{3})""")
    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private const val MAX_DETAIL_CHARS = 240

    fun messageFor(
        type: TtsFailureType,
        strings: StringLookup,
        provider: AudioProvider? = null,
        missingLanguage: Language? = null
    ): String = when (type) {
        TtsFailureType.DISABLED -> strings(R.string.tts_error_disabled)
        TtsFailureType.CONFIG -> if (provider == AudioProvider.SAMOSA_AI) {
            strings(R.string.tts_error_samosa_auth)
        } else {
            strings(R.string.tts_error_config)
        }
        TtsFailureType.VOICE_MISSING -> if (missingLanguage != null) {
            strings(R.string.speech_voice_not_installed, strings(missingLanguage.nameRes))
        } else {
            strings(R.string.tts_error_voice_missing_generic)
        }
        TtsFailureType.AUTH -> if (provider == AudioProvider.SAMOSA_AI) {
            strings(R.string.tts_error_samosa_auth)
        } else {
            strings(R.string.error_authentication_failed_http_401_please)
        }
        TtsFailureType.NETWORK -> strings(R.string.tts_error_network)
        TtsFailureType.TIMEOUT -> strings(R.string.tts_error_timeout)
        TtsFailureType.RATE_LIMITED -> strings(R.string.tts_error_rate_limited)
        TtsFailureType.SERVER -> strings(R.string.tts_error_server)
        TtsFailureType.EMPTY_TEXT -> strings(R.string.tts_error_empty_text)
        TtsFailureType.INVALID_AUDIO -> strings(R.string.tts_error_audio_invalid)
        TtsFailureType.PLAYBACK -> strings(R.string.tts_error_playback)
        TtsFailureType.ENGINE_INIT -> strings(R.string.tts_error_init_failed)
        TtsFailureType.PERMISSION -> strings(R.string.tts_error_permission)
        TtsFailureType.UNKNOWN -> strings(R.string.tts_error_unknown)
    }

    fun of(
        type: TtsFailureType,
        strings: StringLookup,
        detail: String? = null,
        ttsCode: Int? = null,
        httpCode: Int? = null,
        missingLanguage: Language? = null,
        provider: AudioProvider? = null,
        messageOverride: String? = null
    ): TtsFailure = TtsFailure(
        type = type,
        message = messageOverride ?: messageFor(type, strings, provider, missingLanguage),
        detail = detail?.take(MAX_DETAIL_CHARS),
        ttsCode = ttsCode,
        httpCode = httpCode,
        missingLanguage = missingLanguage,
        provider = provider
    )

    /** Classifies an Android [TextToSpeech] error code from `onError(id, code)`. */
    fun fromTtsCode(
        code: Int,
        strings: StringLookup,
        provider: AudioProvider = AudioProvider.ANDROID
    ): TtsFailure {
        val type = when (code) {
            TextToSpeech.ERROR_NETWORK_TIMEOUT -> TtsFailureType.TIMEOUT
            TextToSpeech.ERROR_NETWORK -> TtsFailureType.NETWORK
            TextToSpeech.ERROR_OUTPUT -> TtsFailureType.PLAYBACK
            TextToSpeech.ERROR_SYNTHESIS -> TtsFailureType.PLAYBACK
            TextToSpeech.ERROR_SERVICE -> TtsFailureType.ENGINE_INIT
            TextToSpeech.ERROR_INVALID_REQUEST -> TtsFailureType.CONFIG
            TextToSpeech.ERROR_NOT_INSTALLED_YET -> TtsFailureType.VOICE_MISSING
            else -> TtsFailureType.UNKNOWN
        }
        return TtsFailure(
            type = type,
            message = HumanReadableError.fromTtsCode(code, strings),
            detail = "ttsCode=$code",
            ttsCode = code,
            provider = provider
        )
    }

    /** Classifies an HTTP status from `/audio/speech` or `/models`. */
    fun fromHttpCode(
        code: Int,
        body: String?,
        strings: StringLookup,
        provider: AudioProvider? = null
    ): TtsFailure {
        val cleanDetail = extractErrorDetail(body)
        val type = when (code) {
            401, 402, 403 -> TtsFailureType.AUTH
            408, 504 -> TtsFailureType.TIMEOUT
            429 -> TtsFailureType.RATE_LIMITED
            in 500..599 -> TtsFailureType.SERVER
            in 400..499 -> TtsFailureType.CONFIG
            else -> TtsFailureType.UNKNOWN
        }
        val message = when (code) {
            401 -> if (provider == AudioProvider.SAMOSA_AI) {
                strings(R.string.tts_error_samosa_auth)
            } else {
                strings(R.string.tts_error_auth_api, code)
            }
            402 -> strings(R.string.error_out_of_credits_http_402)
            403 -> if (provider == AudioProvider.SAMOSA_AI && cleanDetail == null) {
                strings(R.string.tts_error_samosa_auth)
            } else {
                HumanReadableError.fromHttpCode(code, cleanDetail, strings)
            }
            429 -> strings(R.string.tts_error_rate_limited)
            else -> HumanReadableError.fromHttpCode(code, cleanDetail, strings)
        }
        return TtsFailure(
            type = type,
            message = message,
            detail = cleanDetail ?: "HTTP $code",
            httpCode = code,
            provider = provider
        )
    }

    /** Classifies an exception from HTTP synthesis, model discovery, or playback. */
    @Suppress("ReturnCount")
    fun fromThrowable(
        error: Throwable?,
        strings: StringLookup,
        provider: AudioProvider? = null
    ): TtsFailure {
        if (error == null) return of(TtsFailureType.UNKNOWN, strings, provider = provider)
        if (error is TtsFailureException) return error.failure
        if (error is AudioHttpException) return fromHttpCode(error.code, error.body, strings, provider)
        if (error is AudioEmptyException) {
            return of(
                TtsFailureType.INVALID_AUDIO,
                strings,
                detail = error.message,
                provider = provider,
                messageOverride = strings(R.string.tts_error_audio_empty)
            )
        }
        if (error is AudioInvalidResponseException) {
            return of(
                TtsFailureType.SERVER,
                strings,
                detail = error.message,
                provider = provider,
                messageOverride = strings(R.string.tts_error_with_detail, error.message ?: "invalid response")
            )
        }
        if (error is SocketTimeoutException || error is InterruptedIOException) {
            return of(TtsFailureType.TIMEOUT, strings, detail = error.message, provider = provider)
        }
        if (error is UnknownHostException || error is ConnectException) {
            return of(TtsFailureType.NETWORK, strings, detail = error.message, provider = provider)
        }
        if (error is SecurityException) {
            return of(TtsFailureType.PERMISSION, strings, detail = error.message, provider = provider)
        }
        val raw = error.message.orEmpty()
        HTTP_CODE.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { code ->
            return fromHttpCode(code, raw.substringAfter(":", "").trim().ifBlank { null }, strings, provider)
        }
        if (error is IOException) {
            return of(
                TtsFailureType.NETWORK,
                strings,
                detail = raw.ifBlank { error.javaClass.simpleName },
                provider = provider
            )
        }
        val safeDetail = raw.takeIf { it.isNotBlank() && !looksLikeHtml(it) }?.take(160)
        return TtsFailure(
            type = TtsFailureType.UNKNOWN,
            message = if (safeDetail != null) {
                strings(R.string.tts_error_with_detail, safeDetail)
            } else {
                strings(R.string.tts_error_unknown)
            },
            detail = safeDetail ?: error.javaClass.simpleName,
            provider = provider
        )
    }

    /** Safely extracts a short human-readable detail from JSON or plain text, dropping HTML payloads. */
    internal fun extractErrorDetail(body: String?): String? {
        val trimmed = body?.trim().orEmpty()
        if (trimmed.isEmpty() || looksLikeHtml(trimmed)) return null
        val jsonDetail = runCatching {
            val obj = jsonParser.parseToJsonElement(trimmed) as? JsonObject ?: return@runCatching null
            listOf("detail", "message", "error").firstNotNullOfOrNull { key ->
                when (val value = obj[key]) {
                    is JsonPrimitive -> value.content.takeIf { it.isNotBlank() }
                    is JsonObject -> (value["message"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                    else -> null
                }
            }
        }.getOrNull()
        val candidate = (jsonDetail ?: trimmed).replace(Regex("\\s+"), " ").trim()
        if (candidate.isEmpty() || looksLikeHtml(candidate)) return null
        return candidate.take(MAX_DETAIL_CHARS)
    }

    private fun looksLikeHtml(text: String): Boolean {
        val lower = text.lowercase()
        return lower.startsWith("<!doctype") || lower.startsWith("<html") || lower.contains("</body>")
    }
}

/** Parsed PCM payload extracted from a validated RIFF/WAVE response. */
internal data class ParsedPcmAudio(
    val pcmData: ByteArray,
    val sampleRateHz: Int,
    val channelCount: Int,
    val bitsPerSample: Int
) {
    val frameBytes: Int get() = channelCount * (bitsPerSample / BITS_PER_BYTE)
    val frameCount: Int get() = pcmData.size / frameBytes
    val durationMs: Long get() = if (sampleRateHz > 0) frameCount * 1000L / sampleRateHz else 0L

    private companion object {
        const val BITS_PER_BYTE = 8
    }
}

internal sealed class AudioParseResult {
    data class Valid(val audio: ParsedPcmAudio) : AudioParseResult()
    data class Invalid(val reason: AudioInvalidReason, val detail: String) : AudioParseResult()
}

internal enum class AudioInvalidReason {
    EMPTY,
    MALFORMED,
    UNSUPPORTED
}

/**
 * Pure-JVM RIFF/WAVE parser for API TTS responses. Walks chunks instead of
 * assuming a fixed 44-byte header and validates PCM format, channels, sample
 * rate, bit depth, and frame alignment before bytes reach [android.media.AudioTrack].
 */
internal object TtsAudioParser {
    private const val MIN_WAV_BYTES = 44
    private const val RIFF_HEADER_BYTES = 12
    private const val CHUNK_HEADER_BYTES = 8
    private const val FMT_MIN_BYTES = 16
    private const val PCM_FORMAT = 1
    private const val STREAMED_SIZE = 0xFFFFFFFFL
    private const val MIN_SAMPLE_RATE_HZ = 8_000
    private const val MAX_SAMPLE_RATE_HZ = 96_000
    private const val REQUIRED_BITS_PER_SAMPLE = 16
    private const val MAX_CHANNELS = 2

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun parseWav(bytes: ByteArray): AudioParseResult {
        if (bytes.isEmpty()) {
            return AudioParseResult.Invalid(AudioInvalidReason.EMPTY, "empty response")
        }
        if (bytes.size < MIN_WAV_BYTES || !bytes.ascii(0, "RIFF") || !bytes.ascii(8, "WAVE")) {
            return AudioParseResult.Invalid(AudioInvalidReason.MALFORMED, "missing RIFF/WAVE header")
        }

        var offset = RIFF_HEADER_BYTES.toLong()
        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var hasFmt = false
        var dataOffset = -1
        var dataLength = -1

        while (offset + CHUNK_HEADER_BYTES <= bytes.size.toLong()) {
            val idx = offset.toInt()
            val chunkSize = bytes.leInt(idx + 4).toLong() and 0xFFFFFFFFL
            val payloadOffset = offset + CHUNK_HEADER_BYTES
            when {
                bytes.ascii(idx, "fmt ") -> {
                    if (chunkSize < FMT_MIN_BYTES || payloadOffset + FMT_MIN_BYTES > bytes.size.toLong()) {
                        return AudioParseResult.Invalid(AudioInvalidReason.MALFORMED, "truncated fmt chunk")
                    }
                    val body = payloadOffset.toInt()
                    audioFormat = bytes.leShort(body)
                    channels = bytes.leShort(body + 2)
                    sampleRate = bytes.leInt(body + 4)
                    bitsPerSample = bytes.leShort(body + 14)
                    hasFmt = true
                }
                bytes.ascii(idx, "data") -> {
                    val remaining = bytes.size.toLong() - payloadOffset
                    if (remaining <= 0L) {
                        return AudioParseResult.Invalid(AudioInvalidReason.EMPTY, "empty WAV data chunk")
                    }
                    val resolvedLength = when {
                        chunkSize == 0L || chunkSize == STREAMED_SIZE -> remaining
                        chunkSize > remaining -> {
                            return AudioParseResult.Invalid(
                                AudioInvalidReason.MALFORMED,
                                "truncated WAV data chunk (declared $chunkSize, got $remaining)"
                            )
                        }
                        else -> chunkSize
                    }
                    dataOffset = payloadOffset.toInt()
                    dataLength = resolvedLength.toInt()
                    break
                }
            }
            val padded = chunkSize + (chunkSize and 1L)
            val next = payloadOffset + padded
            if (next <= offset || next > bytes.size.toLong()) {
                return AudioParseResult.Invalid(AudioInvalidReason.MALFORMED, "chunk extends past end of audio")
            }
            offset = next
        }

        if (!hasFmt || dataOffset < 0 || dataLength <= 0) {
            return AudioParseResult.Invalid(AudioInvalidReason.MALFORMED, "missing fmt or data chunk")
        }
        if (audioFormat != PCM_FORMAT) {
            return AudioParseResult.Invalid(AudioInvalidReason.UNSUPPORTED, "unsupported WAV encoding: $audioFormat")
        }
        if (channels !in 1..MAX_CHANNELS) {
            return AudioParseResult.Invalid(AudioInvalidReason.UNSUPPORTED, "unsupported channel count: $channels")
        }
        if (sampleRate !in MIN_SAMPLE_RATE_HZ..MAX_SAMPLE_RATE_HZ) {
            return AudioParseResult.Invalid(AudioInvalidReason.UNSUPPORTED, "unsupported sample rate: $sampleRate")
        }
        if (bitsPerSample != REQUIRED_BITS_PER_SAMPLE) {
            return AudioParseResult.Invalid(AudioInvalidReason.UNSUPPORTED, "unsupported bit depth: $bitsPerSample")
        }
        val frameBytes = channels * (bitsPerSample / 8)
        if (dataLength < frameBytes || dataLength % frameBytes != 0) {
            return AudioParseResult.Invalid(AudioInvalidReason.MALFORMED, "misaligned PCM data length: $dataLength")
        }
        return AudioParseResult.Valid(
            ParsedPcmAudio(
                pcmData = bytes.copyOfRange(dataOffset, dataOffset + dataLength),
                sampleRateHz = sampleRate,
                channelCount = channels,
                bitsPerSample = bitsPerSample
            )
        )
    }

    private fun ByteArray.ascii(offset: Int, expected: String): Boolean {
        if (offset + expected.length > size) return false
        return expected.indices.all { i -> this[offset + i] == expected[i].code.toByte() }
    }

    private fun ByteArray.leShort(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.leInt(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)
}
