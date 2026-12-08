package com.gotcha.ui

import com.gotcha.image.ImageType
import com.gotcha.image.imageTypeOf
import com.gotcha.image.withExtension
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * What the viewer's Save and Share hand over. The review of PR #206 found a
 * generated PNG saved as its 1024 px JPEG preview under a `.png` name, and an
 * unreadable image saved as a 0-byte file reported as a success.
 */
class ImageViewerShareableTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 4, 5)

    @Test
    fun `a generated image hands over the original file, not the preview`() {
        val original = temp.newFile("bike.png").apply { writeBytes(png) }

        val image = shareableImage(jpeg, "bike.png", original.absolutePath)!!

        assertArrayEquals(png, image.bytes)
        assertEquals("bike.png", image.name)
        assertEquals("image/png", image.type.mime)
    }

    @Test
    fun `a preview is named and typed as the JPEG it is`() {
        val image = shareableImage(jpeg, "bike.png", sourcePath = null)!!

        assertArrayEquals(jpeg, image.bytes)
        assertEquals("bike.jpg", image.name)
        assertEquals("image/jpeg", image.type.mime)
    }

    @Test
    fun `an original that is gone falls back to the preview`() {
        val image = shareableImage(jpeg, "bike.png", File(temp.root, "deleted.png").absolutePath)!!

        assertArrayEquals(jpeg, image.bytes)
        assertEquals("bike.jpg", image.name)
    }

    @Test
    fun `nothing readable gives nothing to save`() {
        assertNull(shareableImage(null, "bike.png", sourcePath = null))
        assertNull(shareableImage(ByteArray(0), "bike.png", sourcePath = null))
    }

    @Test
    fun `the type is read from the bytes`() {
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        assertEquals(ImageType.WEBP, imageTypeOf(webp))
        assertEquals(ImageType.GIF, imageTypeOf("GIF89a".toByteArray(Charsets.ISO_8859_1)))
        assertEquals(ImageType.PNG, imageTypeOf(png))
        assertEquals(ImageType.JPEG, imageTypeOf(jpeg))
    }

    @Test
    fun `only an image extension is replaced`() {
        assertEquals("sunset.png", withExtension("sunset.jpg", ImageType.PNG))
        assertEquals("v1.final.png", withExtension("v1.final", ImageType.PNG))
        assertEquals("photo.jpg", withExtension("photo", ImageType.JPEG))
    }
}
