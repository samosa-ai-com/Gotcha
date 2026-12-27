package com.gotcha.audio

import android.app.Application
import android.speech.tts.TextToSpeech
import androidx.test.core.app.ApplicationProvider
import com.gotcha.i18n.Language
import com.gotcha.i18n.stringLookup
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TtsFailureTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val strings get() = app.stringLookup()

    @Test
    fun `every TtsFailureType produces a non-blank localized message`() {
        for (type in TtsFailureType.entries) {
            val failure = TtsFailures.of(type, strings, missingLanguage = Language.HINDI)
            assertEquals(type, failure.type)
            assertTrue("blank message for $type", failure.message.isNotBlank())
        }
    }

    @Test
    fun `fromTtsCode classifies Android TTS error codes`() {
        assertEquals(TtsFailureType.TIMEOUT, TtsFailures.fromTtsCode(TextToSpeech.ERROR_NETWORK_TIMEOUT, strings).type)
        assertEquals(TtsFailureType.NETWORK, TtsFailures.fromTtsCode(TextToSpeech.ERROR_NETWORK, strings).type)
        assertEquals(TtsFailureType.PLAYBACK, TtsFailures.fromTtsCode(TextToSpeech.ERROR_OUTPUT, strings).type)
        assertEquals(TtsFailureType.PLAYBACK, TtsFailures.fromTtsCode(TextToSpeech.ERROR_SYNTHESIS, strings).type)
        assertEquals(TtsFailureType.ENGINE_INIT, TtsFailures.fromTtsCode(TextToSpeech.ERROR_SERVICE, strings).type)
        assertEquals(TtsFailureType.CONFIG, TtsFailures.fromTtsCode(TextToSpeech.ERROR_INVALID_REQUEST, strings).type)
        assertEquals(
            TtsFailureType.VOICE_MISSING,
            TtsFailures.fromTtsCode(TextToSpeech.ERROR_NOT_INSTALLED_YET, strings).type
        )
        assertEquals(TtsFailureType.UNKNOWN, TtsFailures.fromTtsCode(-42, strings).type)
    }

    @Test
    fun `fromHttpCode differentiates Samosa auth, API key auth, credits, quota, timeout, and 5xx`() {
        val samosa401 = TtsFailures.fromHttpCode(401, null, strings, AudioProvider.SAMOSA_AI)
        assertEquals(TtsFailureType.AUTH, samosa401.type)
        assertTrue(samosa401.message.contains("Samosa AI"))

        val api401 = TtsFailures.fromHttpCode(401, """{"error":"bad key"}""", strings, AudioProvider.API)
        assertEquals(TtsFailureType.AUTH, api401.type)
        assertTrue(api401.message.contains("HTTP 401"))
        assertTrue(api401.message.contains("API key"))

        val outOfCredits = TtsFailures.fromHttpCode(402, null, strings, AudioProvider.SAMOSA_AI)
        assertEquals(TtsFailureType.AUTH, outOfCredits.type)
        assertTrue(outOfCredits.message.contains("402"))

        val html403 = TtsFailures.fromHttpCode(
            403,
            "<html><body>Forbidden secret</body></html>",
            strings,
            AudioProvider.API
        )
        assertEquals(TtsFailureType.AUTH, html403.type)
        assertFalse("raw HTML must never leak into user message", html403.message.contains("<html>"))

        val quota = TtsFailures.fromHttpCode(429, null, strings, AudioProvider.API)
        assertEquals(TtsFailureType.RATE_LIMITED, quota.type)
        assertTrue(quota.retryable)

        val server503 = TtsFailures.fromHttpCode(503, """{"detail":"overloaded"}""", strings, AudioProvider.API)
        assertEquals(TtsFailureType.SERVER, server503.type)
        assertEquals(503, server503.httpCode)
        assertTrue(server503.retryable)
    }

    @Test
    fun `fromThrowable maps network, timeout, empty audio, invalid response, permission, and HTTP IO`() {
        assertEquals(TtsFailureType.TIMEOUT, TtsFailures.fromThrowable(SocketTimeoutException("read"), strings).type)
        assertEquals(TtsFailureType.NETWORK, TtsFailures.fromThrowable(UnknownHostException("no host"), strings).type)
        assertEquals(TtsFailureType.NETWORK, TtsFailures.fromThrowable(ConnectException("refused"), strings).type)
        assertEquals(
            TtsFailureType.INVALID_AUDIO,
            TtsFailures.fromThrowable(AudioEmptyException("empty"), strings).type
        )
        assertEquals(
            TtsFailureType.SERVER,
            TtsFailures.fromThrowable(AudioInvalidResponseException("bad json"), strings).type
        )
        assertEquals(TtsFailureType.PERMISSION, TtsFailures.fromThrowable(SecurityException("denied"), strings).type)

        val wrappedHttp = TtsFailures.fromThrowable(IOException("HTTP 401: bad key"), strings, AudioProvider.API)
        assertEquals(TtsFailureType.AUTH, wrappedHttp.type)
        assertEquals(401, wrappedHttp.httpCode)
        assertTrue(wrappedHttp.message.contains("HTTP 401"))
    }

    @Test
    fun `parseWav reads format metadata and skips extra chunks before data`() {
        val pcm = byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0, 5, 0, 6, 0, 7, 0, 8, 0)
        val wav = buildWav(
            pcm = pcm,
            sampleRate = 44100,
            channels = 2,
            bitsPerSample = 16,
            extraChunk = "LIST" to byteArrayOf(1, 2, 3, 4, 5) // odd length tests word-alignment padding
        )
        val parsed = TtsAudioParser.parseWav(wav)
        assertTrue("expected valid WAV, got $parsed", parsed is AudioParseResult.Valid)
        val audio = (parsed as AudioParseResult.Valid).audio
        assertEquals(44100, audio.sampleRateHz)
        assertEquals(2, audio.channelCount)
        assertEquals(16, audio.bitsPerSample)
        assertArrayEquals(pcm, audio.pcmData)
    }

    @Test
    fun `parseWav rejects empty, non-WAV, truncated, overflowing, and unsupported audio`() {
        assertEquals(
            AudioInvalidReason.EMPTY,
            (TtsAudioParser.parseWav(ByteArray(0)) as AudioParseResult.Invalid).reason
        )
        assertEquals(
            AudioInvalidReason.MALFORMED,
            (TtsAudioParser.parseWav("""{"error":"nope"}""".toByteArray()) as AudioParseResult.Invalid).reason
        )
        assertEquals(
            AudioInvalidReason.MALFORMED,
            (TtsAudioParser.parseWav(ByteArray(20)) as AudioParseResult.Invalid).reason
        )
        val floatWav = buildWav(ByteArray(16), audioFormat = 3, sampleRate = 24000, channels = 1, bitsPerSample = 16)
        assertEquals(
            AudioInvalidReason.UNSUPPORTED,
            (TtsAudioParser.parseWav(floatWav) as AudioParseResult.Invalid).reason
        )
        val badBits = buildWav(ByteArray(16), sampleRate = 24000, channels = 1, bitsPerSample = 8)
        assertEquals(
            AudioInvalidReason.UNSUPPORTED,
            (TtsAudioParser.parseWav(badBits) as AudioParseResult.Invalid).reason
        )
        val badChannels = buildWav(ByteArray(16), sampleRate = 24000, channels = 4, bitsPerSample = 16)
        assertEquals(
            AudioInvalidReason.UNSUPPORTED,
            (TtsAudioParser.parseWav(badChannels) as AudioParseResult.Invalid).reason
        )
        val misaligned = buildWav(ByteArray(5), sampleRate = 24000, channels = 1, bitsPerSample = 16)
        assertEquals(
            AudioInvalidReason.MALFORMED,
            (TtsAudioParser.parseWav(misaligned) as AudioParseResult.Invalid).reason
        )
        val emptyData = buildWav(ByteArray(0), sampleRate = 24000, channels = 1, bitsPerSample = 16)
        assertEquals(
            AudioInvalidReason.EMPTY,
            (TtsAudioParser.parseWav(emptyData) as AudioParseResult.Invalid).reason
        )
    }

    companion object {
        fun buildWav(
            pcm: ByteArray,
            sampleRate: Int = 24000,
            channels: Int = 1,
            bitsPerSample: Int = 16,
            audioFormat: Int = 1,
            extraChunk: Pair<String, ByteArray>? = null,
            declaredDataSize: Int = pcm.size
        ): ByteArray {
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val extraSize = extraChunk?.let { 8 + it.second.size + (it.second.size and 1) } ?: 0
            val totalSize = 12 + extraSize + 24 + 8 + pcm.size
            val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("RIFF".toByteArray(Charsets.US_ASCII))
            buf.putInt(totalSize - 8)
            buf.put("WAVE".toByteArray(Charsets.US_ASCII))
            extraChunk?.let { (id, payload) ->
                buf.put(id.toByteArray(Charsets.US_ASCII))
                buf.putInt(payload.size)
                buf.put(payload)
                if ((payload.size and 1) != 0) buf.put(0)
            }
            buf.put("fmt ".toByteArray(Charsets.US_ASCII))
            buf.putInt(16)
            buf.putShort(audioFormat.toShort())
            buf.putShort(channels.toShort())
            buf.putInt(sampleRate)
            buf.putInt(byteRate)
            buf.putShort(blockAlign.toShort())
            buf.putShort(bitsPerSample.toShort())
            buf.put("data".toByteArray(Charsets.US_ASCII))
            buf.putInt(declaredDataSize)
            buf.put(pcm)
            return buf.array()
        }
    }
}
