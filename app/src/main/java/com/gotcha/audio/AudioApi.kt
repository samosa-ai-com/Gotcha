package com.gotcha.audio

import android.util.Log
import com.gotcha.BuildConfig
import com.gotcha.auth.SamosaAuthInterceptor
import com.gotcha.util.GotchaLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.logging.HttpLoggingInterceptor
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume

/** The recording is bigger than this client will upload in one transcription. */
class AudioTooLargeException(val bytes: Long, val limit: Long) : IOException(
    "Recording is ${bytes / (1024 * 1024)} MB; the transcription limit is ${limit / (1024 * 1024)} MB"
)

/** A local problem with the audio file itself, already classified for the user. */
class AudioFileException(val type: SttFailureType, detail: String) : IOException(detail)

/** An HTTP error from the audio endpoint, kept structured so it can be explained. */
class AudioHttpException(val code: Int, val body: String?) :
    IOException("HTTP $code: ${body?.take(200).orEmpty()}")

/** The speech synthesis endpoint returned an empty audio payload. */
class AudioEmptyException(detail: String) : IOException(detail)

/** The models discovery endpoint returned an empty or malformed payload. */
class AudioInvalidResponseException @JvmOverloads constructor(
    detail: String,
    cause: Throwable? = null
) : IOException(detail, cause)

/**
 * HTTP client for the audio API (STT + TTS).
 * Uses OkHttp directly (not Retrofit) to handle streaming + multipart uploads easily.
 *
 * Transcriptions of long dictation are uploaded as a stream: the file is copied
 * into the request sink, never read into a byte array, so a 20-minute recording
 * costs a request-sized buffer instead of its own size in heap. The read/write
 * timeouts are sized for those uploads ([timeoutSeconds]), with a much shorter
 * connect timeout so an unreachable host fails fast.
 */
class AudioApi(
    private val baseUrl: String,
    private val apiKey: String,
    /** Read/write timeout. Long enough for a 15+ minute upload and its transcript. */
    private val timeoutSeconds: Long = DEFAULT_IO_TIMEOUT_SECONDS,
    /** Connect timeout: a dead host should not hold the mic button for minutes. */
    private val connectTimeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    /** Overall call timeout (0 = unbounded, appropriate for long STT uploads). */
    private val callTimeoutSeconds: Long = 0L,
    /** Invoked when the server returns HTTP 401 — fires the Samosa session
     *  invalidation path so the user re-signs in. */
    private val onUnauthorized: (() -> Unit)? = null
) {
    private val client: OkHttpClient
    internal val callTimeoutMillis: Int get() = client.callTimeoutMillis
    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    init {
        val logging = HttpLoggingInterceptor().apply {
            // The request URL (the configured provider endpoint) is not user
            // content we should ship to release logcat; keep tracing debug-only.
            level = if (BuildConfig.DEBUG) {
                HttpLoggingInterceptor.Level.BASIC
            } else {
                HttpLoggingInterceptor.Level.NONE
            }
            redactHeader("Authorization")
        }
        client = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .apply {
                if (callTimeoutSeconds > 0L) callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
            }
            // Adds the bearer token; for Samosa AI it also keeps the session renewed.
            .addInterceptor(SamosaAuthInterceptor(apiKey, onUnauthorized))
            .addInterceptor(logging)
            .build()
    }

    /** Fetch available models from the API, preserving HTTP/network/format errors. */
    @Suppress("CyclomaticComplexMethod")
    fun listAudioModelsResult(): Result<List<AudioModel>> = try {
        val url = "${baseUrl.trimEnd('/')}/models"
        try { GotchaLog.d("AudioApi") { "Fetching models from: $url" } } catch (_: Throwable) {}
        val request = Request.Builder().url(url).get().build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string()
            if (!response.isSuccessful) {
                try { Log.w("AudioApi", "Models request failed: HTTP ${response.code}") } catch (_: Throwable) {}
                throw AudioHttpException(response.code, body)
            }
            if (body.isNullOrBlank()) {
                throw AudioInvalidResponseException("Empty models response")
            }
            try {
                GotchaLog.d("AudioApi") { "Models response (first 200 chars): ${body.take(200)}" }
            } catch (_: Throwable) {
            }
            val parsed = parseModelsResponse(body)
            Result.success(parsed)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        try { Log.e("AudioApi", "Failed to list models", e) } catch (_: Throwable) {}
        Result.failure(e)
    }

    /** Fetch available models from the API and categorize them by the `task` field. */
    fun listAudioModels(): List<AudioModel> = listAudioModelsResult().getOrDefault(emptyList())

    private fun parseModelsJsonObject(body: String): JsonObject = try {
        jsonParser.parseToJsonElement(body) as? JsonObject
    } catch (e: Exception) {
        throw AudioInvalidResponseException("Invalid models JSON: ${e.message}", e)
    } ?: throw AudioInvalidResponseException("Models response is not a JSON object")

    private fun parseModelLanguages(modelObj: JsonObject): List<String> = when (val langElem = modelObj["language"]) {
        is kotlinx.serialization.json.JsonArray -> langElem.mapNotNull { l ->
            (l as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        }
        is JsonPrimitive -> listOfNotNull(langElem.contentOrNull?.takeIf { it.isNotBlank() })
        else -> emptyList()
    }

    private fun parseModelVoices(modelObj: JsonObject, category: ModelCategory): List<VoiceInfo> {
        if (category != ModelCategory.TTS) return emptyList()
        val arr = modelObj["voices"] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return arr.mapNotNull innerMap@{ v ->
            when (v) {
                is JsonObject -> {
                    val vId = (v["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: (v["name"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
                        ?: return@innerMap null
                    VoiceInfo(
                        id = vId,
                        name = (v["name"] as? JsonPrimitive)?.contentOrNull ?: "",
                        language = (v["language"] as? JsonPrimitive)?.contentOrNull ?: "",
                        gender = (v["gender"] as? JsonPrimitive)?.contentOrNull ?: ""
                    )
                }
                is JsonPrimitive -> {
                    val vId = v.contentOrNull?.takeIf { it.isNotBlank() } ?: return@innerMap null
                    VoiceInfo(id = vId)
                }
                else -> null
            }
        }
    }

    private fun parseModelsResponse(body: String): List<AudioModel> {
        val root = parseModelsJsonObject(body)
        val dataArr = try {
            root["data"]?.jsonArray
        } catch (_: Exception) {
            null
        } ?: throw AudioInvalidResponseException("Models response missing 'data' array")
        return dataArr.mapNotNull { element ->
            val modelObj = element as? JsonObject ?: return@mapNotNull null
            val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val task = modelObj["task"]?.jsonPrimitive?.contentOrNull
            val providerType = modelObj["provider_type"]?.jsonPrimitive?.contentOrNull
            val category = AudioModel.categorize(id, task, providerType)
            AudioModel(
                id = id,
                category = category,
                languages = parseModelLanguages(modelObj),
                voices = parseModelVoices(modelObj, category)
            )
        }
    }

    /**
     * Speech-to-text: upload audio and return transcription.
     *
     * The file is never modified and never deleted here — the caller owns the
     * recording's lifetime (see [VoiceInputController]).
     */
    fun transcribe(
        audioFile: File,
        model: String,
        language: String? = null,
        contentType: String = "audio/m4a"
    ): Result<String> = try {
        val request = buildTranscriptionRequest(
            audioFile = audioFile,
            model = model,
            language = language,
            contentType = contentType
        )
        client.newCall(request).execute().use { response ->
            Result.success(parseTranscriptionResponse(response))
        }
    } catch (e: CancellationException) {
        // Cancelling the caller's job must cancel the request, not become a
        // "transcription failed" result that the failure card reports.
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Cancellable speech-to-text: cancels the underlying OkHttp call when the
     * coroutine is cancelled or when [onCallCreated]'s caller invokes `call.cancel()`.
     *
     * OkHttp's internal `callTimeout` deadline also sets `call.isCanceled() == true`
     * while delivering `InterruptedIOException("timeout")`, so only explicit caller
     * cancellation ([isCallerCancelled] or coroutine cancellation) maps to
     * [CancellationException]; internal deadlines stay as timeout failures.
     */
    suspend fun transcribeCancellable(
        audioFile: File,
        model: String,
        language: String? = null,
        contentType: String = "audio/m4a",
        onCallCreated: ((Call) -> Unit)? = null,
        isCallerCancelled: () -> Boolean = { false }
    ): Result<String> = suspendCancellableCoroutine { cont ->
        val coroutineCancelled = AtomicBoolean(false)
        val request = try {
            buildTranscriptionRequest(
                audioFile = audioFile,
                model = model,
                language = language,
                contentType = contentType,
                isCancelled = { coroutineCancelled.get() || isCallerCancelled() }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cont.resume(Result.failure(e))
            return@suspendCancellableCoroutine
        }
        val call = client.newCall(request)
        onCallCreated?.invoke(call)
        cont.invokeOnCancellation {
            coroutineCancelled.set(true)
            call.cancel()
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isActive) return
                if (coroutineCancelled.get() || isCallerCancelled()) {
                    cont.resume(Result.failure(CancellationException("Transcription request cancelled")))
                } else {
                    cont.resume(Result.failure(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use { parseTranscriptionResponse(it) }
                    if (!cont.isActive) return
                    cont.resume(Result.success(text))
                } catch (e: CancellationException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                } catch (e: Exception) {
                    if (!cont.isActive) return
                    if (coroutineCancelled.get() || isCallerCancelled()) {
                        cont.resume(Result.failure(CancellationException("Transcription request cancelled")))
                    } else {
                        cont.resume(Result.failure(e))
                    }
                }
            }
        })
    }

    private fun buildTranscriptionRequest(
        audioFile: File,
        model: String,
        language: String?,
        contentType: String,
        isCancelled: () -> Boolean = { false }
    ): Request {
        val fileError = when {
            !audioFile.isFile -> FileNotFoundException("Recording not found: ${audioFile.name}")
            audioFile.length() == 0L -> AudioFileException(
                SttFailureType.EMPTY_AUDIO,
                "Recording '${audioFile.name}' is empty"
            )
            audioFile.length() > MAX_UPLOAD_BYTES -> AudioTooLargeException(audioFile.length(), MAX_UPLOAD_BYTES)
            else -> null
        }
        if (fileError != null) throw fileError
        val url = "${baseUrl.trimEnd('/')}/audio/transcriptions"
        val boundary = "Boundary-${System.currentTimeMillis()}"
        val extraFields = mutableMapOf("model" to model)
        if (!language.isNullOrBlank()) {
            extraFields["language"] = language.trim()
        }
        val body = buildMultipartBody(
            boundary = boundary,
            file = audioFile,
            fieldName = "file",
            contentType = contentType,
            extraFields = extraFields,
            isCancelled = isCancelled
        )
        return Request.Builder()
            .url(url)
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .post(body)
            .build()
    }

    private fun parseTranscriptionResponse(response: Response): String {
        val responseBody = response.body?.string() ?: throw IOException("Empty response")
        if (!response.isSuccessful) throw AudioHttpException(response.code, responseBody)
        val jsonObj = jsonParser.parseToJsonElement(responseBody).jsonObject
        return jsonObj["text"]?.jsonPrimitive?.contentOrNull ?: ""
    }

    /**
     * Text-to-speech: synthesize speech and return audio bytes.
     * Preserves HTTP/network failures, validates non-empty audio, and never
     * swallows coroutine cancellation.
     * @param voice must be a valid voice ID from the model's voice list.
     */
    fun synthesize(text: String, model: String, voice: String): Result<ByteArray> = try {
        val request = buildSpeechRequest(text, model, voice)
        client.newCall(request).execute().use { response ->
            Result.success(readSpeechBytes(response))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Cancellable speech synthesis: cancels the underlying OkHttp call when the
     * coroutine is cancelled or when [onCallCreated]'s caller invokes `call.cancel()`.
     *
     * OkHttp's internal `callTimeout` deadline also sets `call.isCanceled() == true`
     * while delivering `InterruptedIOException("timeout")`, so only explicit caller
     * cancellation ([isCallerCancelled] or coroutine cancellation) maps to
     * [CancellationException]; internal deadlines stay as timeout failures.
     */
    suspend fun synthesizeCancellable(
        text: String,
        model: String,
        voice: String,
        onCallCreated: ((Call) -> Unit)? = null,
        isCallerCancelled: () -> Boolean = { false }
    ): Result<ByteArray> = suspendCancellableCoroutine { cont ->
        val request = try {
            buildSpeechRequest(text, model, voice)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            cont.resume(Result.failure(e))
            return@suspendCancellableCoroutine
        }
        val coroutineCancelled = AtomicBoolean(false)
        val call = client.newCall(request)
        onCallCreated?.invoke(call)
        cont.invokeOnCancellation {
            coroutineCancelled.set(true)
            call.cancel()
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!cont.isActive) return
                if (coroutineCancelled.get() || isCallerCancelled()) {
                    cont.resume(Result.failure(CancellationException("Speech request cancelled")))
                } else {
                    cont.resume(Result.failure(e))
                }
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val bytes = response.use { readSpeechBytes(it) }
                    if (!cont.isActive) return
                    cont.resume(Result.success(bytes))
                } catch (e: CancellationException) {
                    if (cont.isActive) cont.resume(Result.failure(e))
                } catch (e: Exception) {
                    if (!cont.isActive) return
                    if (coroutineCancelled.get() || isCallerCancelled()) {
                        cont.resume(Result.failure(CancellationException("Speech request cancelled")))
                    } else {
                        cont.resume(Result.failure(e))
                    }
                }
            }
        })
    }

    private fun buildSpeechRequest(text: String, model: String, voice: String): Request {
        val url = "${baseUrl.trimEnd('/')}/audio/speech"
        val json = buildJsonObject {
            put("model", model)
            put("input", text)
            put("voice", voice)
            put("response_format", "wav")
        }
        val requestBody = json.toString().toRequestBody("application/json".toMediaType())
        return Request.Builder()
            .url(url)
            .post(requestBody)
            .build()
    }

    private fun readSpeechBytes(response: Response): ByteArray {
        if (!response.isSuccessful) {
            val errBody = response.body?.string()
            throw AudioHttpException(response.code, errBody)
        }
        val bytes = response.body?.bytes()
        if (bytes == null || bytes.isEmpty()) throw AudioEmptyException("Empty audio response body")
        return bytes
    }

    /**
     * Streams the multipart body: only the small text fields are held in memory,
     * the recording is copied from its file straight into the socket.
     */
    private fun buildMultipartBody(
        boundary: String,
        file: File,
        fieldName: String,
        contentType: String,
        extraFields: Map<String, String>,
        isCancelled: () -> Boolean = { false }
    ): RequestBody {
        val prefix = StringBuilder()
        for ((key, value) in extraFields) {
            prefix.append("--$boundary\r\n")
            prefix.append("Content-Disposition: form-data; name=\"$key\"\r\n\r\n")
            prefix.append(value)
            prefix.append("\r\n")
        }
        prefix.append("--$boundary\r\n")
        prefix.append("Content-Disposition: form-data; name=\"$fieldName\"; filename=\"${file.name}\"\r\n")
        prefix.append("Content-Type: $contentType\r\n\r\n")
        val prefixBytes = prefix.toString().toByteArray(Charsets.UTF_8)
        val suffixBytes = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val fileLength = file.length()

        return object : RequestBody() {
            override fun contentType() = "multipart/form-data; boundary=$boundary".toMediaType()

            override fun contentLength(): Long = prefixBytes.size + fileLength + suffixBytes.size

            override fun writeTo(sink: BufferedSink) {
                sink.write(prefixBytes)
                file.source().use { source ->
                    val buffer = okio.Buffer()
                    while (true) {
                        if (isCancelled()) throw IOException("Transcription request cancelled")
                        val read = source.read(buffer, UPLOAD_CHUNK_BYTES)
                        if (read == -1L) break
                        sink.write(buffer, read)
                    }
                }
                if (isCancelled()) throw IOException("Transcription request cancelled")
                sink.write(suffixBytes)
            }
        }
    }

    companion object {
        /** Long recording uploads and slow Whisper-class endpoints. */
        const val DEFAULT_IO_TIMEOUT_SECONDS = 300L

        /** Fail fast when the host is unreachable instead of holding the mic for 5 minutes. */
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 30L

        /** Speech-tuned timeouts so TTS synthesis fails fast instead of hanging for minutes. */
        const val DEFAULT_SPEECH_CONNECT_TIMEOUT_SECONDS = 15L
        const val DEFAULT_SPEECH_TIMEOUT_SECONDS = 30L
        const val DEFAULT_SPEECH_CALL_TIMEOUT_SECONDS = 45L

        /** Hard client-side ceiling for one upload; the store caps recordings far below this. */
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024

        private const val UPLOAD_CHUNK_BYTES = 64L * 1024
    }
}
