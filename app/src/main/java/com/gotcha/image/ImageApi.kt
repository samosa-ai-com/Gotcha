package com.gotcha.image

import android.util.Log
import com.gotcha.auth.SamosaAuthInterceptor
import com.gotcha.util.GotchaLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * HTTP client for `POST /v1/images/generations` on the Samosa gateway.
 *
 * Lives beside [com.gotcha.audio.AudioApi] and follows the same shape: OkHttp
 * directly, the session JWT attached by [SamosaAuthInterceptor], and a typed
 * result instead of exceptions so a tool can turn a failure into a sentence the
 * user understands.
 *
 * The request body carries only the fields the gateway accepts — `model`,
 * `prompt` and `size` — because the gateway rejects everything else with a 422
 * (generation parameters such as steps, seed or negative prompts are not user
 * surface there).
 */
class ImageApi(
    private val baseUrl: String,
    private val apiKey: String,
    private val timeoutSeconds: Long = 300L,
    /** Invoked on HTTP 401 so the Samosa session invalidation path can fire. */
    private val onUnauthorized: (() -> Unit)? = null
) {
    /** A generated image: raw PNG/JPEG bytes plus what the gateway reported. */
    data class GeneratedImage(
        val bytes: ByteArray,
        /** `revised_prompt` when the provider supplies one; never invented by us. */
        val revisedPrompt: String? = null
    ) {
        /** Byte arrays need structural equality; the data class default is identity. */
        override fun equals(other: Any?): Boolean =
            this === other || (other is GeneratedImage &&
                bytes.contentEquals(other.bytes) && revisedPrompt == other.revisedPrompt)

        override fun hashCode(): Int = 31 * bytes.contentHashCode() + (revisedPrompt?.hashCode() ?: 0)
    }

    /**
     * A failure the caller can show to the user.
     *
     * [insufficientCredits] is separated from the generic error case because it
     * has a specific remedy (top up) and a specific message, and the gateway
     * signals it with 402 rather than a generic 4xx.
     */
    class ImageApiException(
        message: String,
        val statusCode: Int? = null,
        val insufficientCredits: Boolean = false
    ) : IOException(message)

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        // Image generation is slow compared with chat: a hosted GPU backend
        // commonly takes 20s or more per image, so the read timeout must
        // outlast that rather than the 10s default.
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .addInterceptor(SamosaAuthInterceptor(apiKey, onUnauthorized))
        .build()

    /**
     * Generate one image for [prompt].
     *
     * @param model gateway model id, e.g. `samosa-image`.
     * @param size one of the gateway's canonical sizes.
     * @throws ImageApiException on any failure, with a message safe to show.
     */
    fun generate(model: String, prompt: String, size: String): GeneratedImage {
        val body = buildJsonObject {
            put("model", model)
            put("prompt", prompt)
            put("size", size)
        }.toString()

        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/images/generations")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        GotchaLog.d(TAG) { "generate model=$model size=$size" }
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw apiError(response.code, text)

            val root = try {
                jsonParser.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                Log.w(TAG, "unreadable image response", e)
                throw ImageApiException("The server sent a reply this app could not read.", response.code)
            }
            val first = root["data"]?.jsonArray?.firstOrNull()?.jsonObject
                ?: throw ImageApiException("The server did not return an image.", response.code)
            val b64 = first["b64_json"]?.jsonPrimitive?.contentOrNull
                ?: throw ImageApiException("The server did not return image data.", response.code)
            val bytes = try {
                android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw ImageApiException("The image data was corrupt.", response.code)
            }
            if (bytes.isEmpty()) throw ImageApiException("The server returned an empty image.", response.code)
            return GeneratedImage(bytes, first["revised_prompt"]?.jsonPrimitive?.contentOrNull)
        }
    }

    /** Turn an error response into a sentence the user can act on. */
    private fun apiError(code: Int, text: String): ImageApiException {
        val message = try {
            jsonParser.parseToJsonElement(text).jsonObject["error"]?.jsonObject
                ?.get("message")?.jsonPrimitive?.contentOrNull
        } catch (_: Exception) {
            null
        }
        return when (code) {
            401 -> {
                onUnauthorized?.invoke()
                ImageApiException("Your session expired. Sign in again to generate images.", code)
            }
            402 -> ImageApiException(
                message ?: "Not enough credits to generate this image.",
                code,
                insufficientCredits = true
            )
            422 -> ImageApiException(message ?: "That request was not valid.", code)
            else -> ImageApiException(message ?: "Image generation failed (HTTP $code).", code)
        }
    }

    private companion object {
        const val TAG = "ImageApi"
    }
}
