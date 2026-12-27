package com.gotcha.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * [SttEngine] must never be the thing that loses a recording: a transcription
 * leaves the file exactly as it found it, whatever the endpoint answered. The
 * caller decides when a confirmed transcript means the audio can go.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SttEngineTranscriptionTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var server: MockWebServer
    private lateinit var engine: SttEngine
    private lateinit var audioFile: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        engine = SttEngine(application, apiBaseUrl = server.url("/v1").toString(), apiKey = "key")
        audioFile = File.createTempFile("stt-engine", ".m4a").apply {
            writeBytes(ByteArray(2048) { 6 })
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        audioFile.delete()
    }

    @Test
    fun `a failed transcription leaves the file untouched`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("server down"))

        val result = engine.transcribeApi(audioFile, "whisper-1", "en")

        assertTrue(result.isFailure)
        assertTrue("the recording must survive a failed transcription", audioFile.isFile)
        assertEquals(2048L, audioFile.length())
    }

    @Test
    fun `a successful transcription leaves cleanup to the caller`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"hello"}"""))

        val result = engine.transcribeApi(audioFile, "whisper-1", "en")

        assertEquals("hello", result.getOrThrow())
        assertTrue("the engine must not delete audio", audioFile.isFile)
    }

    @Test
    fun `a missing API configuration is a classified failure, not a crash`() = runBlocking {
        val unconfigured = SttEngine(application)
        val result = unconfigured.transcribeApi(audioFile, "whisper-1", "en")
        val error = result.exceptionOrNull()
        assertTrue(error is SttFailureException)
        assertEquals(SttFailureType.CONFIG, (error as SttFailureException).failure.type)
        assertTrue(audioFile.isFile)
    }

    @Test
    fun `pushing stop without a recording reports a failure instead of a null`() = runBlocking {
        val result = engine.stopListeningAndTranscribe(AudioProvider.API, "whisper-1", "en")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is SttFailureException)
        assertEquals(SttFailureType.AUDIO, (error as SttFailureException).failure.type)
    }

    @Test
    fun `an unconfigured provider says so and keeps no audio`() = runBlocking {
        val result = engine.stopListeningAndTranscribe(AudioProvider.NONE, "", "")
        assertFalse(result.isSuccess)
        assertEquals(
            SttFailureType.CONFIG,
            (result.exceptionOrNull() as SttFailureException).failure.type
        )
    }
}
