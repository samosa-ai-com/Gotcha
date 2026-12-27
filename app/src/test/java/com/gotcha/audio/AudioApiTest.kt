package com.gotcha.audio

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class AudioApiTest {

    private lateinit var server: MockWebServer
    private lateinit var audioApi: AudioApi

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        audioApi = AudioApi(
            baseUrl = server.url("/v1").toString(),
            apiKey = "custom-audio-key"
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || needle.size > haystack.size) return -1
        for (i in 0..haystack.size - needle.size) {
            var matches = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matches = false
                    break
                }
            }
            if (matches) return i
        }
        return -1
    }

    @Test
    fun `listAudioModels parses string array voices`() {
        val jsonResponse = """
            {
              "data": [
                {
                  "id": "kokoro-tts",
                  "task": "text-to-speech",
                  "voices": ["af_heart", "af_bella", "am_adam"]
                }
              ]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(jsonResponse))

        val models = audioApi.listAudioModels()
        assertEquals(1, models.size)
        assertEquals("kokoro-tts", models[0].id)
        assertEquals(ModelCategory.TTS, models[0].category)
        val expectedVoices = listOf(
            VoiceInfo(id = "af_heart"),
            VoiceInfo(id = "af_bella"),
            VoiceInfo(id = "am_adam")
        )
        assertEquals(expectedVoices, models[0].voices)
        assertEquals("af_heart", models[0].defaultVoice)

        val recordedRequest = server.takeRequest()
        assertEquals("Bearer custom-audio-key", recordedRequest.getHeader("Authorization"))
    }

    @Test
    fun `listAudioModels parses object array voices with language and gender`() {
        val jsonResponse = """
            {
              "data": [
                {
                  "id": "speaches-ai/Kokoro-82M-v1.0-ONNX",
                  "task": "text-to-speech",
                  "language": ["multilingual"],
                  "voices": [
                    {"id": "af_heart", "name": "af_heart", "language": "en-us", "gender": "female"},
                    {"id": "am_adam", "name": "am_adam", "language": "en-us", "gender": "male"}
                  ]
                },
                {
                  "id": "faster-whisper-medium",
                  "task": "automatic-speech-recognition",
                  "language": ["en", "es", "fr"]
                }
              ]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(jsonResponse))

        val models = audioApi.listAudioModels()
        assertEquals(2, models.size)

        val tts = models[0]
        assertEquals("speaches-ai/Kokoro-82M-v1.0-ONNX", tts.id)
        assertEquals(listOf("multilingual"), tts.languages)
        assertEquals(2, tts.voices.size)
        assertEquals("af_heart", tts.voices[0].id)
        assertEquals("en-us", tts.voices[0].language)
        assertEquals("female", tts.voices[0].gender)
        assertEquals("af_heart — English (United States), female", tts.voices[0].displayLabel)

        val stt = models[1]
        assertEquals("faster-whisper-medium", stt.id)
        assertEquals(ModelCategory.STT, stt.category)
        assertEquals(listOf("en", "es", "fr"), stt.languages)
    }

    @Test
    fun `onUnauthorized is invoked when the models endpoint returns 401`() {
        var calls = 0
        val api = AudioApi(
            baseUrl = server.url("/v1").toString(),
            apiKey = "expired-token",
            onUnauthorized = { calls++ }
        )
        server.enqueue(MockResponse().setResponseCode(401))
        api.listAudioModels()
        assertEquals(1, calls)
    }

    @Test
    fun `onUnauthorized is not invoked on a 200 response`() {
        var calls = 0
        val api = AudioApi(
            baseUrl = server.url("/v1").toString(),
            apiKey = "good-token",
            onUnauthorized = { calls++ }
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"data":[]}"""))
        api.listAudioModels()
        assertEquals(0, calls)
    }

    @Test
    fun `listAudioModels parses provider_type as a category hint`() {
        val jsonResponse = """
            {
              "data": [
                {"id": "kokoro-82m", "provider_type": "tts", "voices": ["af_heart"]},
                {"id": "whisper-1", "provider_type": "stt"},
                {"id": "my-llm", "provider_type": "llm"}
              ]
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(jsonResponse))

        val models = audioApi.listAudioModels()
        assertEquals(3, models.size)
        assertEquals(ModelCategory.TTS, models[0].category)
        assertEquals(ModelCategory.STT, models[1].category)
        assertEquals(ModelCategory.LLM, models[2].category)
    }

    @Test
    fun `401 on transcribe also fires onUnauthorized`() {
        var calls = 0
        val api = AudioApi(
            baseUrl = server.url("/v1").toString(),
            apiKey = "expired-token",
            onUnauthorized = { calls++ }
        )
        server.enqueue(MockResponse().setResponseCode(401))
        val audioFile = java.io.File.createTempFile("stt", ".m4a")
        try {
            audioFile.writeBytes(ByteArray(8))
            val result = api.transcribe(audioFile, model = "m", language = "en")
            assert(result.isFailure)
        } finally {
            audioFile.delete()
        }
        assertEquals(1, calls)
    }

    @Test
    fun `transcribe streams the whole file with an exact content length`() {
        val audioFile = java.io.File.createTempFile("stt-stream", ".m4a")
        try {
            val payload = ByteArray(512 * 1024) { (it % 251).toByte() }
            audioFile.writeBytes(payload)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"streamed"}"""))

            val result = audioApi.transcribe(audioFile, model = "whisper-1", language = "en")

            assertEquals("streamed", result.getOrThrow())
            val request = server.takeRequest()
            val body = request.body.readByteArray()
            // Multipart framing + the full file: the body was streamed from the
            // file, and contentLength() is computed from file.length() so the
            // request is not chunked into an unbounded buffer.
            assert(body.size > payload.size)
            assertEquals(body.size.toLong(), request.getHeader("Content-Length")?.toLong())
            val prefix = String(body, 0, 400, Charsets.UTF_8)
            assert(prefix.contains("name=\"model\""))
            assert(prefix.contains("filename=\"${audioFile.name}\""))
            // The uploaded bytes still match the file after the framing.
            val marker = "Content-Type: audio/m4a\r\n\r\n".toByteArray()
            val start = indexOf(body, marker) + marker.size
            assert(start >= marker.size)
            assert(body.copyOfRange(start, start + payload.size).contentEquals(payload))
        } finally {
            audioFile.delete()
        }
    }

    @Test
    fun `a long upload does not use the short default timeouts`() {
        // A 15-minute recording is uploaded over a slow link; 30s read/write
        // timeouts (the old default) would abort it mid-upload.
        assert(AudioApi.DEFAULT_IO_TIMEOUT_SECONDS >= 300L)
        assert(AudioApi.DEFAULT_CONNECT_TIMEOUT_SECONDS <= 30L)
    }

    @Test
    fun `http failures keep their status for classification`() {
        val audioFile = java.io.File.createTempFile("stt-error", ".m4a")
        try {
            audioFile.writeBytes(ByteArray(64))
            server.enqueue(MockResponse().setResponseCode(413).setBody("too big"))
            val error = audioApi.transcribe(audioFile, model = "whisper-1").exceptionOrNull()
            assert(error is AudioHttpException)
            assertEquals(413, (error as AudioHttpException).code)
        } finally {
            audioFile.delete()
        }
    }

    @Test
    fun `transcribe refuses a missing or empty file instead of uploading nothing`() {
        val missing = audioApi.transcribe(java.io.File("does-not-exist.m4a"), model = "m")
        assert(missing.exceptionOrNull() is java.io.FileNotFoundException)

        val empty = java.io.File.createTempFile("stt-empty", ".m4a")
        try {
            val result = audioApi.transcribe(empty, model = "m")
            val error = result.exceptionOrNull()
            assert(error is AudioFileException)
            assertEquals(SttFailureType.EMPTY_AUDIO, (error as AudioFileException).type)
        } finally {
            empty.delete()
        }
    }

    @Test
    fun `transcribe never deletes the recording`() {
        val audioFile = java.io.File.createTempFile("stt-keep", ".m4a")
        try {
            audioFile.writeBytes(ByteArray(64))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"text":"kept"}"""))
            audioApi.transcribe(audioFile, model = "m")
            assert(audioFile.isFile)
        } finally {
            audioFile.delete()
        }
    }

    @Test
    fun `listAudioModelsResult preserves HTTP and malformed JSON errors`() {
        server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))
        val httpErr = audioApi.listAudioModelsResult().exceptionOrNull()
        assert(httpErr is AudioHttpException)
        assertEquals(429, (httpErr as AudioHttpException).code)

        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        assert(audioApi.listAudioModelsResult().exceptionOrNull() is AudioInvalidResponseException)

        server.enqueue(MockResponse().setResponseCode(200).setBody("{not json"))
        assert(audioApi.listAudioModelsResult().exceptionOrNull() is AudioInvalidResponseException)

        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"items":[]}"""))
        assert(audioApi.listAudioModelsResult().exceptionOrNull() is AudioInvalidResponseException)
    }

    @Test
    fun `synthesize preserves HTTP status codes and rejects empty audio`() {
        var unauthorizedCalls = 0
        val api = AudioApi(
            baseUrl = server.url("/v1").toString(),
            apiKey = "bad-key",
            onUnauthorized = { unauthorizedCalls++ }
        )
        for (code in listOf(401, 402, 403, 429, 500)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("err-$code"))
            val err = api.synthesize("hello", "kokoro", "af_heart").exceptionOrNull()
            assert(err is AudioHttpException)
            assertEquals(code, (err as AudioHttpException).code)
        }
        assertEquals(1, unauthorizedCalls)

        server.enqueue(MockResponse().setResponseCode(200).setBody(""))
        val emptyErr = api.synthesize("hello", "kokoro", "af_heart").exceptionOrNull()
        assert(emptyErr is AudioEmptyException)
    }

    @Test
    fun `synthesizeCancellable cancels in-flight HTTP call`() = kotlinx.coroutines.runBlocking {
        val wav = TtsFailureTest.buildWav(ByteArray(2400))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(5, java.util.concurrent.TimeUnit.SECONDS)
                .setBody(okio.Buffer().write(wav))
        )
        var createdCall: okhttp3.Call? = null
        val job = launch(kotlinx.coroutines.Dispatchers.IO) {
            audioApi.synthesizeCancellable("hello", "kokoro", "af_heart", onCallCreated = { createdCall = it })
        }
        val deadline = System.currentTimeMillis() + 2_000
        while (System.currentTimeMillis() < deadline && createdCall == null) {
            Thread.sleep(10)
        }
        assert(createdCall != null)
        job.cancel()
        job.join()
        assert(createdCall!!.isCanceled())
    }

    @Test
    fun `speech timeouts are shorter than long STT upload defaults`() {
        assert(AudioApi.DEFAULT_SPEECH_TIMEOUT_SECONDS < AudioApi.DEFAULT_IO_TIMEOUT_SECONDS)
        assert(AudioApi.DEFAULT_SPEECH_CONNECT_TIMEOUT_SECONDS <= AudioApi.DEFAULT_CONNECT_TIMEOUT_SECONDS)
        assert(AudioApi.DEFAULT_SPEECH_CALL_TIMEOUT_SECONDS > AudioApi.DEFAULT_SPEECH_TIMEOUT_SECONDS)
    }

    @Test
    fun `synthesizeCancellable preserves overall callTimeout as InterruptedIOException instead of CancellationException`() =
        kotlinx.coroutines.runBlocking {
            val wav = TtsFailureTest.buildWav(ByteArray(2400))
            val shortDeadlineApi = AudioApi(
                baseUrl = server.url("/v1").toString(),
                apiKey = "key",
                timeoutSeconds = 5,
                connectTimeoutSeconds = 5,
                callTimeoutSeconds = 1
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBodyDelay(3, java.util.concurrent.TimeUnit.SECONDS)
                    .setBody(okio.Buffer().write(wav))
            )
            val result = shortDeadlineApi.synthesizeCancellable("hello", "kokoro", "af_heart")
            assert(result.isFailure)
            val err = result.exceptionOrNull()
            assert(err is java.io.InterruptedIOException) { "expected InterruptedIOException, got $err" }
            assert(
                err !is kotlin.coroutines.cancellation.CancellationException
            ) { "timeout must not map to cancellation" }
        }

    @Test
    fun `synthesizeCancellable maps explicit caller cancellation flag to CancellationException`() =
        kotlinx.coroutines.runBlocking {
            val wav = TtsFailureTest.buildWav(ByteArray(2400))
            var cancelled = false
            var createdCall: okhttp3.Call? = null
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBodyDelay(5, java.util.concurrent.TimeUnit.SECONDS)
                    .setBody(okio.Buffer().write(wav))
            )
            val deferred = async(kotlinx.coroutines.Dispatchers.IO) {
                audioApi.synthesizeCancellable(
                    text = "hello",
                    model = "kokoro",
                    voice = "af_heart",
                    onCallCreated = { createdCall = it },
                    isCallerCancelled = { cancelled }
                )
            }
            val deadline = System.currentTimeMillis() + 2_000
            while (System.currentTimeMillis() < deadline && createdCall == null) {
                Thread.sleep(10)
            }
            cancelled = true
            createdCall!!.cancel()
            val err = deferred.await().exceptionOrNull()
            assert(err is kotlin.coroutines.cancellation.CancellationException) {
                "expected CancellationException, got $err"
            }
        }

    @Test
    fun `transcribeCancellable cancels latched in-flight upload quietly`() = kotlinx.coroutines.runBlocking {
        val arrived = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                arrived.countDown()
                release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody("""{"text":"too late"}""")
            }
        }
        val audioFile = java.io.File.createTempFile("stt-cancel", ".m4a")
        audioFile.writeBytes(ByteArray(128 * 1024) { 7 })
        try {
            var createdCall: okhttp3.Call? = null
            var result: Result<String>? = null
            var cancelled: Throwable? = null
            val job = launch(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    result = audioApi.transcribeCancellable(
                        audioFile = audioFile,
                        model = "whisper-1",
                        language = "en",
                        onCallCreated = { createdCall = it }
                    )
                } catch (e: Throwable) {
                    cancelled = e
                }
            }
            assert(arrived.await(3, java.util.concurrent.TimeUnit.SECONDS)) { "upload did not reach server" }
            val start = System.currentTimeMillis()
            job.cancel()
            job.join()
            val elapsedMs = System.currentTimeMillis() - start
            assert(elapsedMs < 2_000) { "cancel took ${elapsedMs}ms instead of aborting immediately" }
            assert(createdCall != null && createdCall!!.isCanceled()) { "underlying OkHttp call was not cancelled" }
            assert(result == null) { "cancelled upload must not return a failure result: $result" }
            assert(cancelled is kotlin.coroutines.cancellation.CancellationException) {
                "expected CancellationException, got $cancelled"
            }
            assert(audioFile.isFile)
        } finally {
            release.countDown()
            audioFile.delete()
        }
    }

    @Test
    fun `transcribeCancellable maps caller cancellation flag to CancellationException and preserves callTimeout`() =
        kotlinx.coroutines.runBlocking {
            val audioFile = java.io.File.createTempFile("stt-cancel-flag", ".m4a")
            audioFile.writeBytes(ByteArray(1024) { 3 })
            try {
                var cancelled = false
                var createdCall: okhttp3.Call? = null
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBodyDelay(5, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody("""{"text":"late"}""")
                )
                val deferred = async(kotlinx.coroutines.Dispatchers.IO) {
                    audioApi.transcribeCancellable(
                        audioFile = audioFile,
                        model = "whisper-1",
                        onCallCreated = { createdCall = it },
                        isCallerCancelled = { cancelled }
                    )
                }
                val deadline = System.currentTimeMillis() + 2_000
                while (System.currentTimeMillis() < deadline && createdCall == null) {
                    Thread.sleep(10)
                }
                cancelled = true
                createdCall!!.cancel()
                val err = deferred.await().exceptionOrNull()
                assert(err is kotlin.coroutines.cancellation.CancellationException) {
                    "expected CancellationException, got $err"
                }

                val shortDeadlineApi = AudioApi(
                    baseUrl = server.url("/v1").toString(),
                    apiKey = "key",
                    timeoutSeconds = 5,
                    connectTimeoutSeconds = 5,
                    callTimeoutSeconds = 1
                )
                server.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBodyDelay(3, java.util.concurrent.TimeUnit.SECONDS)
                        .setBody("""{"text":"timeout"}""")
                )
                val timeoutErr = shortDeadlineApi.transcribeCancellable(audioFile, "whisper-1").exceptionOrNull()
                assert(
                    timeoutErr is java.io.InterruptedIOException
                ) { "expected InterruptedIOException, got $timeoutErr" }
                assert(timeoutErr !is kotlin.coroutines.cancellation.CancellationException)
            } finally {
                audioFile.delete()
            }
        }
}
