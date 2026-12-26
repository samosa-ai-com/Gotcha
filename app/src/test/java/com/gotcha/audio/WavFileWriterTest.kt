package com.gotcha.audio

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * The hands-free VAD streams PCM into this writer, so a long turn costs a
 * fixed-size buffer rather than growing the heap. The header is repaired on
 * close and must describe exactly the data that followed it.
 */
class WavFileWriterTest {

    private val file = File.createTempFile("wav-writer", ".wav")

    @After
    fun tearDown() {
        file.delete()
    }

    @Test
    fun `the closed file is a valid mono 16-bit wav of exactly the written pcm`() {
        val pcm = ByteArray(3200) { (it % 127).toByte() }
        WavFileWriter(file, sampleRate = 16_000).use { writer ->
            writer.write(pcm, pcm.size)
            assertEquals(pcm.size.toLong(), writer.bytesWritten)
        }

        val bytes = file.readBytes()
        assertEquals(WavFileWriter.HEADER_BYTES + pcm.size, bytes.size)
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
        assertEquals(36 + pcm.size, readInt(bytes, 4))
        assertEquals(16_000, readInt(bytes, 24))
        assertEquals(16_000 * 2, readInt(bytes, 28))
        assertEquals(1, readShort(bytes, 22))
        assertEquals(16, readShort(bytes, 34))
        assertEquals(pcm.size, readInt(bytes, 40))
        assertArrayEquals(pcm, bytes.copyOfRange(WavFileWriter.HEADER_BYTES, bytes.size))
    }

    @Test
    fun `several writes append in order`() {
        WavFileWriter(file, sampleRate = 8_000).use { writer ->
            writer.write(byteArrayOf(1, 2), 2)
            writer.write(byteArrayOf(3, 4, 5), 3)
            assertEquals(5L, writer.bytesWritten)
        }
        val bytes = file.readBytes()
        assertEquals(5, readInt(bytes, 40))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5), bytes.copyOfRange(WavFileWriter.HEADER_BYTES, bytes.size))
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}
