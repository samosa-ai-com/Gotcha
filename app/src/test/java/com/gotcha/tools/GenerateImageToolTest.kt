package com.gotcha.tools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.gotcha.data.LlmProvider
import com.gotcha.data.Settings
import com.gotcha.image.ImageApi
import com.gotcha.testsupport.ShadowExternalStorageManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * `generate_image`'s contract: what it sends, where it writes, and what it
 * refuses.
 *
 * The properties that matter are all invisible in a manual run — that the
 * upstream model name is the virtual one the user is allowed to see, that a
 * refused request writes nothing, and that a model-supplied file name cannot
 * escape the chat folder.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowExternalStorageManager::class])
class GenerateImageToolTest {

    private lateinit var context: Context
    private lateinit var chatDir: File
    private var previousBase: String = ""

    /** A 1x1 PNG — enough to prove bytes are written and non-empty. */
    private val png = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )

    private class FakeBackend(
        var behaviour: (String, String, String) -> ImageApi.GeneratedImage = { _, _, _ ->
            ImageApi.GeneratedImage(ByteArray(0))
        }
    ) : GenerateImageTool.ImageBackend {
        val calls = mutableListOf<Triple<String, String, String>>()
        override fun generate(model: String, prompt: String, size: String): ImageApi.GeneratedImage {
            calls.add(Triple(model, prompt, size))
            return behaviour(model, prompt, size)
        }
    }

    private val samosaSettings = Settings(
        provider = LlmProvider.SAMOSA_AI,
        samosaSessionToken = "session-token"
    )

    @Before
    fun setUp() {
        ShadowExternalStorageManager.granted = true
        context = ApplicationProvider.getApplicationContext()
        // Mirror the real layout: /sdcard/Gotcha/chats/<name>. Under external
        // storage, i.e. OUTSIDE the app sandbox — which is why saving needs
        // "All files access". A filesDir path would wrongly satisfy the check.
        chatDir = File(
            android.os.Environment.getExternalStorageDirectory(),
            "Gotcha/chats/my-chat_abc123"
        ).apply {
            deleteRecursively()
            mkdirs()
        }
        previousBase = FileResolver.WORKING_DIR_BASE
        FileResolver.WORKING_DIR_BASE = chatDir.absolutePath
    }

    @After
    fun tearDown() {
        FileResolver.WORKING_DIR_BASE = previousBase
        ShadowExternalStorageManager.resetGranted()
    }

    private fun tool(
        settings: Settings = samosaSettings,
        backend: FakeBackend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
    ) = GenerateImageTool(context, loadSettings = { settings }, backendFactory = { _, _ -> backend })

    @Test
    fun `sends the virtual model, the prompt verbatim and the size`() {
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(backend = backend).generate("a red bicycle  at dusk", "1536x1024", null)

        assertTrue(outcome.result.success)
        assertEquals(1, backend.calls.size)
        val (model, prompt, size) = backend.calls.single()
        // The upstream provider model must never be named by the app: users see
        // the virtual model only.
        assertEquals(Settings.DEFAULT_IMAGE_MODEL, model)
        assertEquals("samosa-image-small", model)
        // Interior spacing is the user's, not ours to tidy.
        assertEquals("a red bicycle  at dusk", prompt)
        assertEquals("1536x1024", size)
    }

    @Test
    fun `the settings field names the model the tool calls`() {
        // The field shows Settings.imageModelOrDefault(chosen); the tool must call that same model,
        // whether or not one was chosen (the review found the field showing the first list entry).
        listOf("", "samosa-image-medium").forEach { chosen ->
            val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
            tool(settings = samosaSettings.copy(imageModel = chosen), backend = backend)
                .generate("a bicycle", null, null)
            assertEquals(Settings.imageModelOrDefault(chosen), backend.calls.single().first)
        }
        assertEquals(Settings.DEFAULT_IMAGE_MODEL, Settings.imageModelOrDefault(""))
    }

    @Test
    fun `saves into the current chat folder`() {
        val outcome = tool().generate("a bicycle", null, "bicycle.png")

        assertTrue(outcome.result.success)
        val file = outcome.file
        assertNotNull(file)
        assertEquals(chatDir.absolutePath, file!!.parentFile!!.absolutePath)
        assertTrue(file.exists())
        assertTrue("written bytes should match the reply", file.readBytes().contentEquals(png))
        // The chat's assets screen lists this folder, so the image is a chat asset.
        assertEquals("bicycle.png", file.name)
    }

    @Test
    fun `a reused name gets a suffix instead of overwriting the earlier image`() {
        val first = byteArrayOf(*png, 1)
        val second = byteArrayOf(*png, 2)
        val replies = ArrayDeque(listOf(first, second))
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(replies.removeFirst()) }

        val a = tool(backend = backend).generate("a bicycle", null, "bicycle.png")
        val b = tool(backend = backend).generate("another bicycle", null, "bicycle.png")

        assertEquals("bicycle.png", a.file?.name)
        assertEquals("bicycle-2.png", b.file?.name)
        assertTrue("the first image is untouched", File(chatDir, "bicycle.png").readBytes().contentEquals(first))
        assertTrue(File(chatDir, "bicycle-2.png").readBytes().contentEquals(second))
        assertTrue("the model is told the name actually used", b.result.message.contains("bicycle-2.png"))
    }

    @Test
    fun `the extension always matches the returned format`() {
        assertEquals("sunset.png", tool().generate("a sunset", null, "sunset.jpg").file?.name)
        assertEquals("v1.final.png", tool().generate("a draft", null, "v1.final").file?.name)

        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 1)
        val jpegBackend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(jpeg) }
        assertEquals("cat.jpg", tool(backend = jpegBackend).generate("a cat", null, "cat.png").file?.name)
    }

    @Test
    fun `defaults to a square image and adds a png extension`() {
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(backend = backend).generate("a bicycle", size = null, filename = "bike")

        assertEquals("1024x1024", backend.calls.single().third)
        assertEquals("bike.png", outcome.file?.name)
    }

    @Test
    fun `a rejected size is refused without calling the api`() {
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(backend = backend).generate("a bicycle", "512x512", null)

        assertFalse(outcome.result.success)
        assertNull(outcome.file)
        assertTrue("should have called nothing", backend.calls.isEmpty())
        assertTrue(outcome.result.message.contains("1024x1024"))
    }

    @Test
    fun `an empty prompt is refused without calling the api`() {
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(backend = backend).generate("   ", null, null)

        assertFalse(outcome.result.success)
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun `insufficient credits explains the remedy and writes nothing`() {
        val backend = FakeBackend { _, _, _ ->
            throw ImageApi.ImageApiException(
                "Not enough credits (insufficient_credits)",
                402,
                insufficientCredits = true
            )
        }
        val outcome = tool(backend = backend).generate("a bicycle", null, "bike.png")

        assertFalse(outcome.result.success)
        assertNull(outcome.file)
        assertFalse("no file may be left behind", File(chatDir, "bike.png").exists())
        assertTrue(outcome.result.message.contains("credits", ignoreCase = true))
        assertTrue("should point at where to fix it", outcome.result.message.contains("Account"))
    }

    @Test
    fun `an upstream failure surfaces its message and writes nothing`() {
        val backend = FakeBackend { _, _, _ ->
            throw ImageApi.ImageApiException("Image generation failed (HTTP 502).", 502)
        }
        val outcome = tool(backend = backend).generate("a bicycle", null, "bike.png")

        assertFalse(outcome.result.success)
        assertNull(outcome.file)
        assertFalse(File(chatDir, "bike.png").exists())
        assertTrue(outcome.result.message.contains("502"))
    }

    @Test
    fun `a file name cannot escape the chat folder`() {
        val outcome = tool().generate("a bicycle", null, "../../../etc/passwd")

        assertTrue(outcome.result.success)
        // Traversal is stripped, not honoured: the write stays inside the chat.
        assertEquals(chatDir.absolutePath, outcome.file!!.parentFile!!.absolutePath)
        assertFalse(outcome.file.canonicalPath.contains(".."))
    }

    @Test
    fun `an oversized reply is refused`() {
        val huge = ByteArray((GenerateImageTool.MAX_IMAGE_BYTES + 1).toInt())
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(huge) }
        val outcome = tool(backend = backend).generate("a bicycle", null, "big.png")

        assertFalse(outcome.result.success)
        assertNull(outcome.file)
        assertFalse(File(chatDir, "big.png").exists())
    }

    @Test
    fun `a non-samosa provider is refused with a pointer to settings`() {
        val openAi = Settings(provider = LlmProvider.OPENAI_COMPATIBLE, apiKey = "sk-test")
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(settings = openAi, backend = backend).generate("a bicycle", null, null)

        assertFalse(outcome.result.success)
        assertTrue(backend.calls.isEmpty())
        assertTrue(outcome.result.message.contains("Samosa AI"))
    }

    @Test
    fun `a signed-out session is refused`() {
        val signedOut = Settings(provider = LlmProvider.SAMOSA_AI, samosaSessionToken = "")
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }
        val outcome = tool(settings = signedOut, backend = backend).generate("a bicycle", null, null)

        assertFalse(outcome.result.success)
        assertTrue(backend.calls.isEmpty())
        assertTrue(outcome.result.message.contains("sign", ignoreCase = true))
    }

    @Test
    fun `a missing storage permission is refused before the api is called`() {
        // The chat folders live outside the app sandbox, so saving needs "All
        // files access". Checking after generating would charge the user for
        // an image that can never be saved.
        ShadowExternalStorageManager.granted = false
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }

        val outcome = tool(backend = backend).generate("a bicycle", null, "bike.png")

        assertFalse(outcome.result.success)
        assertNull(outcome.file)
        assertTrue("must not call the API before permission is granted", backend.calls.isEmpty())
        assertEquals(ToolResult.ALL_FILES_ACCESS, outcome.result.needsPermission)
        assertFalse("nothing may be written", File(chatDir, "bike.png").exists())
    }

    @Test
    fun `with permission granted the same request proceeds`() {
        ShadowExternalStorageManager.granted = true
        val backend = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png) }

        val outcome = tool(backend = backend).generate("a bicycle", null, "bike.png")

        assertTrue(outcome.result.success)
        assertEquals(1, backend.calls.size)
        assertTrue(File(chatDir, "bike.png").exists())
    }

    @Test
    fun `the revised prompt is reported back but never invented`() {
        val backend = FakeBackend { _, _, _ ->
            ImageApi.GeneratedImage(png, revisedPrompt = "a red bicycle at golden hour")
        }
        val outcome = tool(backend = backend).generate("red bike", null, null)
        assertTrue(outcome.result.message.contains("a red bicycle at golden hour"))

        val plain = FakeBackend { _, _, _ -> ImageApi.GeneratedImage(png, revisedPrompt = null) }
        val second = tool(backend = plain).generate("red bike", null, null)
        assertFalse(second.result.message.contains("Revised prompt"))
    }
}
