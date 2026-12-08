package com.gotcha.tools

import android.content.Context
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.data.SettingsRepository
import com.gotcha.image.ImageApi
import com.gotcha.image.imageTypeOf
import com.gotcha.image.withExtension
import java.io.File

/**
 * Generates an image from a text prompt through the Samosa gateway and saves it
 * into the current chat's folder.
 *
 * Saving into the chat folder (rather than a global images directory) is what
 * makes the result a **chat asset**: the chat-assets screen lists whatever is in
 * that folder, and the image therefore travels with the conversation it belongs
 * to. The tool writes relative to [FileResolver.WORKING_DIR_BASE], which the
 * engine points at that same folder.
 *
 * Samosa AI only. An image has to be rendered somewhere with a GPU behind it; an
 * arbitrary OpenAI-compatible endpoint is not expected to serve one, and offering
 * it would create a settings field that fails on almost every install.
 */
class GenerateImageTool(
    private val context: Context,
    private val loadSettings: () -> Settings = { SettingsRepository(context).load() },
    private val onUnauthorized: (() -> Unit)? = null,
    /** Overridable for tests; defaults to a real [ImageApi] call. */
    private val backendFactory: (baseUrl: String, apiKey: String) -> ImageBackend = { url, key ->
        val api = ImageApi(url, key, onUnauthorized = onUnauthorized)
        object : ImageBackend {
            override fun generate(model: String, prompt: String, size: String) =
                api.generate(model, prompt, size)
        }
    }
) {

    private val resolver = FileResolver(context)

    /**
     * The tool result plus the file written when generation succeeded.
     *
     * [ToolResult] is text-only, so the caller needs the file separately to show
     * the image in the chat.
     */
    data class Outcome(val result: ToolResult, val file: File? = null)

    companion object {
        /** Canonical sizes the gateway accepts; anything else is a 422. */
        val SIZES = listOf("1024x1024", "1536x1024", "1024x1536")
        const val DEFAULT_SIZE = "1024x1024"

        /** Upper bound on a decoded image, so a bad reply cannot fill the disk. */
        const val MAX_IMAGE_BYTES = 25L * 1024 * 1024

        private val NAME_SAFE = Regex("[^A-Za-z0-9._-]+")

        /** How many `-n` variants of a taken name are tried before giving up. */
        private const val MAX_NAME_TRIES = 999
    }

    /**
     * The single call the tool needs, extracted so tests can fake the network
     * without an HTTP server (the same shape [TranscribeTool.SttBackend] uses).
     */
    interface ImageBackend {
        fun generate(model: String, prompt: String, size: String): ImageApi.GeneratedImage
    }

    /**
     * Run the tool.
     *
     * @param prompt the user's description, sent verbatim.
     * @param size one of [SIZES]; defaults to [DEFAULT_SIZE].
     * @param filename optional file name; its extension is set to match the
     *   returned image's format. The chat folder is chosen for the caller, so a
     *   bare name is expected.
     */
    fun generate(prompt: String?, size: String?, filename: String?): Outcome {
        val cleaned = prompt?.trim().orEmpty()
        if (cleaned.isEmpty()) {
            return Outcome(ToolResult.error("A prompt is required — describe the image you want."))
        }

        val wanted = size?.trim().orEmpty().ifEmpty { DEFAULT_SIZE }
        if (wanted !in SIZES) {
            return Outcome(
                ToolResult.error("Unsupported size '$wanted'. Use one of: ${SIZES.joinToString(", ")}.")
            )
        }

        val settings = loadSettings()
        if (settings.provider != LlmProvider.SAMOSA_AI) {
            return Outcome(
                ToolResult.error(
                    "Image generation needs the Samosa AI provider. The app is currently set to " +
                        "'${settings.provider.label}' — ask the user to switch back in Settings, then retry."
                )
            )
        }
        if (settings.samosaSessionToken.isBlank()) {
            return Outcome(
                ToolResult.error(
                    "Image generation needs a Samosa AI session and there isn't one. Ask the user to sign " +
                        "in again in Settings, then retry."
                )
            )
        }

        // Check the destination is writable BEFORE spending the user's credits.
        // The chat folders live under /sdcard/Gotcha, outside the app sandbox, so
        // saving there needs "All files access". Generating first and failing to
        // save afterwards charges the user for an image they never get.
        val destination = try {
            resolveDestination(filename)
        } catch (e: IllegalArgumentException) {
            return Outcome(ToolResult.error(e.message ?: "Unusable file name."))
        }
        resolver.checkWritePermission(destination)?.let { return Outcome(it) }

        val api = backendFactory(LlmProvider.SAMOSA_BASE_URL, settings.samosaSessionToken)
        val image = try {
            api.generate(settings.imageModel.ifBlank { Settings.DEFAULT_IMAGE_MODEL }, cleaned, wanted)
        } catch (e: ImageApi.ImageApiException) {
            // The API layer already turned the status into a sentence; 402 needs
            // the top-up hint appended because the model cannot infer it.
            val message = if (e.insufficientCredits) {
                "${e.message} Ask the user to add credits in Settings → Account, then retry."
            } else {
                e.message ?: "Image generation failed."
            }
            return Outcome(ToolResult.error(message))
        } catch (e: Exception) {
            return Outcome(ToolResult.error("Image generation failed: ${e.message ?: e::class.simpleName}."))
        }

        if (image.bytes.size > MAX_IMAGE_BYTES) {
            return Outcome(
                ToolResult.error(
                    "The generated image was too large to save (${image.bytes.size / (1024 * 1024)} MB)."
                )
            )
        }

        val saved = try {
            destination.parentFile?.mkdirs()
            // The name's extension follows the bytes the server returned, so
            // the bubble, Save and Share all see the real type.
            val typed = File(destination.parentFile, withExtension(destination.name, imageTypeOf(image.bytes)))
            claimFreeName(typed).also { file ->
                try {
                    file.writeBytes(image.bytes)
                } catch (e: Exception) {
                    file.delete()
                    throw e
                }
            }
        } catch (e: Exception) {
            return Outcome(ToolResult.error("Could not save the image: ${e.message ?: e::class.simpleName}."))
        }

        val relative = relativeToChat(saved)
        val note = image.revisedPrompt?.takeIf { it.isNotBlank() }?.let { "\nRevised prompt: $it" } ?: ""
        return Outcome(
            ToolResult.ok(
                "Generated a $wanted image and saved it as '$relative' (${formatSize(saved.length())}) " +
                    "in this chat's assets; the user can see it and tap it to zoom, save or share. " +
                    "Mention it in one short sentence rather than describing it in detail.$note"
            ),
            saved
        )
    }

    /**
     * [wanted], or `name-2.ext`, `name-3.ext`… when it is taken, created empty so
     * the name is ours. Never an existing file: overwriting one replaces an image
     * the user already paid for, and only the old bubble's preview would be left.
     */
    private fun claimFreeName(wanted: File): File {
        val dir = wanted.parentFile ?: File(".")
        val stem = wanted.nameWithoutExtension
        val ext = wanted.extension.let { if (it.isEmpty()) "" else ".$it" }
        for (n in 1..MAX_NAME_TRIES) {
            val candidate = if (n == 1) wanted else File(dir, "$stem-$n$ext")
            if (candidate.createNewFile()) return candidate
        }
        throw java.io.IOException("'${wanted.name}' and its numbered variants are all taken")
    }

    /**
     * Where the image goes: the current chat folder.
     *
     * Path components in [filename] are stripped — the tool decides the folder,
     * and a model-supplied `../` must not escape it.
     */
    private fun resolveDestination(filename: String?): File {
        val base = File(FileResolver.WORKING_DIR_BASE)
        val raw = filename?.trim()?.takeIf { it.isNotEmpty() }?.let { File(it).name }
            ?: "image-${System.currentTimeMillis()}.png"
        val safe = NAME_SAFE.replace(raw, "-").trim('-', '.', '_').ifEmpty { "image" }
        val named = if (safe.contains('.')) safe else "$safe.png"
        val file = File(base, named)
        require(file.canonicalPath.startsWith(base.canonicalPath + File.separator)) {
            "'$filename' is not a valid file name for this chat."
        }
        return file
    }

    /** Path shown to the model: relative to the chat folder when possible. */
    private fun relativeToChat(file: File): String = try {
        file.relativeTo(File(FileResolver.WORKING_DIR_BASE)).path
    } catch (_: IllegalArgumentException) {
        file.name
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
        bytes >= 1024 -> "${bytes / 1024} KB"
        else -> "$bytes B"
    }
}
