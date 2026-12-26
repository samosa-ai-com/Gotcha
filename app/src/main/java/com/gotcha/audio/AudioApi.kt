package com.gotcha.audio

import android.util.Log
import com.gotcha.BuildConfig
import com.gotcha.auth.SamosaAuthInterceptor
import com.gotcha.util.GotchaLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.logging.HttpLoggingInterceptor
import okio.BufferedSink
import okio.source
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/** The recording is bigger than this client will upload in one transcription. */
class AudioTooLargeException(val bytes: Long, val limit: Long) : IOException(
    "Recording is ${bytes / (1024 * 1024)} MB; the transcription limit is ${limit / (1024 * 1024)} MB"
)

/** A local problem with the audio file itself, already classified for the user. */
class AudioFileException(val type: SttFailureType, detail: String) : IOException(detail)

/** An HTTP error from the audio endpoint, kept structured so it can be explained. */
class AudioHttpException(val code: Int, val body: String?) :
    IOException("HTTP $code: ${body?.take(200).orEmpty()}")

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
    /** Invoked when the server returns HTTP 401 — fires the Samosa session
     *  invalidation path so the user re-signs in. */
    private val onUnauthorized: (() -> Unit)? = null
) {
    private val client: OkHttpClient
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
            // Adds the bearer token; for Samosa AI it also keeps the session renewed.
            .addInterceptor(SamosaAuthInterceptor(apiKey, onUnauthorized))
            .addInterceptor(logging)
            .build()
    }

    /** Fetch available models from the API and categorize them by the `task` field. */
    @Suppress("CyclomaticComplexMethod")
    fun listAudioModels(): List<AudioModel> {
        return try {
            val url = "${baseUrl.trimEnd('/')}/models"
            try { GotchaLog.d("AudioApi") { "Fetching models from: $url" } } catch (_: Throwable) {}
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    try { Log.w("AudioApi", "Models request failed: HTTP ${response.code}") } catch (_: Throwable) {}
                    return@use emptyList()
                }
                val body = response.body?.string() ?: return@use emptyList()
                try {
                    GotchaLog.d("AudioApi") { "Models response (first 200 chars): ${body.take(200)}" }
                } catch (_: Throwable) {
                }
                val jsonObj = jsonParser.parseToJsonElement(body).jsonObject
                val dataArr = jsonObj["data"]?.jsonArray ?: return@use emptyList()
                dataArr.mapNotNull { element ->
                    val modelObj = element.jsonObject
                    val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val task = modelObj["task"]?.jsonPrimitive?.contentOrNull
                    val providerType = modelObj["provider_type"]?.jsonPrimitive?.contentOrNull
                    val category = AudioModel.categorize(id, task, providerType)
                    val languages = when (val langElem = modelObj["language"]) {
                        is kotlinx.serialization.json.JsonArray -> langElem.mapNotNull { l ->
                            l.jsonPrimitive.contentOrNull?.takeIf { it.isNotBlank() }
                        }
                        is JsonPrimitive -> listOfNotNull(langElem.contentOrNull?.takeIf { it.isNotBlank() })
                        else -> emptyList()
                    }
                    val voices = if (category == ModelCategory.TTS) {
                        modelObj["voices"]?.jsonArray?.mapNotNull innerMap@{ v ->
                            when (v) {
                                is JsonObject -> {
                                    val vId = v["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                        ?: v["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                                        ?: return@innerMap null
                                    val vName = v["name"]?.jsonPrimitive?.contentOrNull ?: ""
                                    val vLang = v["language"]?.jsonPrimitive?.contentOrNull ?: ""
                                    val vGender = v["gender"]?.jsonPrimitive?.contentOrNull ?: ""
                                    VoiceInfo(id = vId, name = vName, language = vLang, gender = vGender)
                                }
                                is JsonPrimitive -> {
                                    val vId = v.contentOrNull?.takeIf { it.isNotBlank() } ?: return@innerMap null
                                    VoiceInfo(id = vId)
                                }
                                else -> null
                            }
                        } ?: emptyList()
                    } else {
                        emptyList()
                    }
                    AudioModel(id = id, category = category, languages = languages, voices = voices)
                }
            }
        } catch (e: Exception) {
            try { Log.e("AudioApi", "Failed to list models", e) } catch (_: Throwable) {}
            emptyList()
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
        if (!audioFile.isFile) {
            throw FileNotFoundException("Recording not found: ${audioFile.name}")
        }
        val length = audioFile.length()
        if (length == 0L) {
            throw AudioFileException(SttFailureType.AUDIO, "Recording '${audioFile.name}' is empty")
        }
        if (length > MAX_UPLOAD_BYTES) {
            throw AudioTooLargeException(length, MAX_UPLOAD_BYTES)
        }
        val url = "${baseUrl.trimEnd('/')}/audio/transcriptions"
        val boundary = "Boundary-${System.currentTimeMillis()}"
        val extraFields = mutableMapOf("model" to model)
        if (!language.isNullOrBlank()) {
            extraFields["language"] = language.trim()
        }
        val body = buildMultipartBody(
            boundary,
            audioFile,
            "file",
            contentType,
            extraFields
        )
        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "multipart/form-data; boundary=$boundary")
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string() ?: throw IOException("Empty response")
            if (!response.isSuccessful) throw AudioHttpException(response.code, responseBody)
            val jsonObj = jsonParser.parseToJsonElement(responseBody).jsonObject
            Result.success(jsonObj["text"]?.jsonPrimitive?.contentOrNull ?: "")
        }
    } catch (e: CancellationException) {
        // Cancelling the caller's job must cancel the request, not become a
        // "transcription failed" result that the failure card reports.
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * Text-to-speech: synthesize speech and return audio bytes.
     * @param voice must be a valid voice ID from the model's voice list.
     */
    fun synthesize(text: String, model: String, voice: String): Result<ByteArray> = runCatching {
        val url = "${baseUrl.trimEnd('/')}/audio/speech"
        val json = buildJsonObject {
            put("model", model)
            put("input", text)
            put("voice", voice)
            put("response_format", "wav")
        }
        val requestBody = json.toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(url)
            .post(requestBody)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val errBody = response.body?.string() ?: "no body"
                throw AudioHttpException(response.code, errBody)
            }
            response.body?.bytes() ?: throw IOException("Empty response body")
        }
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
        extraFields: Map<String, String>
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
                file.source().use { source -> sink.writeAll(source) }
                sink.write(suffixBytes)
            }
        }
    }

    companion object {
        /** Long recording uploads and slow Whisper-class endpoints. */
        const val DEFAULT_IO_TIMEOUT_SECONDS = 300L

        /** Fail fast when the host is unreachable instead of holding the mic for 5 minutes. */
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 30L

        /** Hard client-side ceiling for one upload; the store caps recordings far below this. */
        const val MAX_UPLOAD_BYTES = 200L * 1024 * 1024
    }
}
