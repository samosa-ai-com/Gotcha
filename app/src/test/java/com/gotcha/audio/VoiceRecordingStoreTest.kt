package com.gotcha.audio

import android.app.Application
import androidx.test.core.app.ApplicationProvider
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
import java.util.UUID

/**
 * The durable store's contract: under `filesDir` (never the cache), one audio
 * file plus a sidecar per recording, failures never aged out, and a startup
 * scan that keeps what is recoverable instead of dropping it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceRecordingStoreTest {

    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var root: File
    private lateinit var store: VoiceRecordingStore

    @Before
    fun setUp() {
        root = File(application.filesDir, "voice_store_test_${UUID.randomUUID()}")
        store = VoiceRecordingStore(application, root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun createWithAudio(origin: VoiceOrigin = VoiceOrigin.CHAT): VoiceRecording {
        val recording = store.create(
            origin = origin,
            provider = AudioProvider.API,
            model = "whisper-1",
            language = "en",
            contentType = "audio/m4a"
        )!!
        store.audioFile(recording).writeBytes(ByteArray(4096) { 1 })
        return recording
    }

    @Test
    fun `recordings live under filesDir, not the cache`() {
        val recording = createWithAudio()
        val audio = store.audioFile(recording)
        assertTrue(audio.absolutePath.startsWith(application.filesDir.absolutePath))
        assertFalse(audio.absolutePath.startsWith(application.cacheDir.absolutePath))
        assertTrue("the sidecar is written before the first sample", store.sidecarFile(recording).isFile)
        assertEquals(VoiceRecordingState.RECORDING, store.load(recording.id)?.state)
    }

    @Test
    fun `a failed recording is not deleted and shows up as pending`() {
        val recording = createWithAudio()
        store.update(recording.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.SERVER.name),
                attempts = 2
            )
        }

        // Re-scanning many times must not age it out.
        repeat(3) { store.recover() }

        assertTrue(store.audioFile(recording).isFile)
        val pending = store.pending(setOf(VoiceOrigin.CHAT))
        assertEquals(1, pending.size)
        assertEquals(2, pending.first().attempts)
        assertEquals(SttFailureType.SERVER.name, pending.first().failure?.type)
    }

    @Test
    fun `cancel is the only deleting action`() {
        val recording = createWithAudio()
        store.delete(recording)
        assertFalse(store.audioFile(recording).exists())
        assertFalse(store.sidecarFile(recording).exists())
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `an interrupted recording is kept as ready`() {
        val recording = createWithAudio()
        val recovered = store.recover()

        assertEquals(1, recovered.size)
        assertEquals(VoiceRecordingState.READY, recovered.first().state)
        assertTrue(store.audioFile(recording).isFile)
    }

    @Test
    fun `an interrupted transcription comes back as a retryable failure`() {
        val recording = createWithAudio()
        store.update(recording.id) { it.copy(state = VoiceRecordingState.TRANSCRIBING) }

        val recovered = store.recover()

        assertEquals(VoiceRecordingState.FAILED, recovered.first().state)
        assertEquals(SttFailureType.UNKNOWN.name, recovered.first().failure?.type)
        assertTrue(store.audioFile(recording).isFile)
    }

    @Test
    fun `a corrupt sidecar does not lose the audio`() {
        val recording = createWithAudio()
        store.sidecarFile(recording).writeText("{ this is not json")

        val recovered = store.recover()

        assertEquals(1, recovered.size)
        assertEquals(VoiceOrigin.RECOVERED, recovered.first().origin)
        assertEquals(recording.fileName, recovered.first().fileName)
        assertTrue(store.audioFile(recording).isFile)
        // The unreadable metadata is kept beside the recording for diagnosis.
        assertTrue(root.listFiles().orEmpty().any { it.name.endsWith(".corrupt") })
    }

    @Test
    fun `an audio file with no sidecar is adopted`() {
        val orphan = File(root.apply { mkdirs() }, "orphan_recording.wav")
        orphan.writeBytes(ByteArray(2048) { 2 })

        val recovered = store.recover()

        assertEquals(1, recovered.size)
        assertEquals(VoiceOrigin.RECOVERED, recovered.first().origin)
        assertEquals(VoiceRecordingState.READY, recovered.first().state)
        assertTrue(store.sidecarFile(recovered.first()).isFile)
        assertTrue(orphan.isFile)
    }

    @Test
    fun `an entry with no audio and no transcript is dropped, but a failed one is reported`() {
        val neverStarted = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "m",
            language = "en"
        )!!
        store.recover()
        assertTrue("a recorder that never wrote a byte has nothing to keep", store.list().isEmpty())
        assertFalse(store.sidecarFile(neverStarted).exists())

        // A failure is sticky even when the recorder never started (attempts
        // stays 0, no bytes): only Cancel may discard it, never a scan.
        val failed = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "m",
            language = "en"
        )!!
        store.update(failed.id) { it.copy(state = VoiceRecordingState.FAILED, attempts = 0) }
        val recovered = store.recover()
        assertEquals(1, recovered.size)
        assertEquals(SttFailureType.MISSING_AUDIO.name, recovered.first().failure?.type)
        assertEquals(0, recovered.first().attempts)
        assertTrue(store.sidecarFile(failed).isFile)
    }

    @Test
    fun `a failed recording with a reason and no audio survives a restart`() {
        val failed = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.API,
            model = "m",
            language = "en"
        )!!
        store.update(failed.id) {
            it.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.STORAGE.name)
            )
        }

        repeat(2) { store.recover() }

        val recovered = store.list().single()
        assertEquals(VoiceRecordingState.FAILED, recovered.state)
        assertEquals(SttFailureType.STORAGE.name, recovered.failure?.type)
        assertTrue(store.sidecarFile(recovered).isFile)
    }

    @Test
    fun `a zero-byte orphan with no sidecar is cleaned up`() {
        File(root.apply { mkdirs() }, "empty_take.m4a").writeBytes(ByteArray(0))

        val recovered = store.recover()

        assertTrue(recovered.isEmpty())
        assertFalse(File(root, "empty_take.m4a").exists())
    }

    @Test
    fun `orphans with the same basename get distinct ids`() {
        root.mkdirs()
        File(root, "memo.m4a").writeBytes(ByteArray(128) { 1 })
        File(root, "memo.wav").writeBytes(ByteArray(128) { 2 })

        val recovered = store.recover()
        assertEquals(2, recovered.size)
        assertEquals(2, recovered.map { it.id }.toSet().size)
        // Cancel/Retry for one must resolve to exactly that recording.
        recovered.forEach { recording ->
            assertEquals(recording.fileName, store.load(recording.id)?.fileName)
        }
        assertTrue(File(root, "memo.m4a").isFile)
        assertTrue(File(root, "memo.wav").isFile)
    }

    @Test
    fun `old corrupt sidecars are pruned but the newest are kept`() {
        root.mkdirs()
        repeat(9) { index ->
            val corrupt = File(root, "broken_$index.json.corrupt")
            corrupt.writeText("{ not json")
            corrupt.setLastModified(1_600_000_000_000L + index * 1_000)
        }

        store.recover()

        val left = root.listFiles { f -> f.name.endsWith(".corrupt") }.orEmpty()
        assertEquals(5, left.size)
    }

    @Test
    fun `a recognizer entry has no audio and is retired to a failure`() {
        val recording = store.create(
            origin = VoiceOrigin.CHAT,
            provider = AudioProvider.ANDROID,
            model = "android",
            language = "en-US",
            hasAudio = false
        )!!
        assertEquals(VoiceRecordingState.READY, recording.state)

        val recovered = store.recover()

        assertEquals(1, recovered.size)
        assertEquals(VoiceRecordingState.FAILED, recovered.first().state)
        assertFalse(recovered.first().hasAudio)
    }

    @Test
    fun `a transcribed recording is not offered as pending`() {
        val recording = createWithAudio()
        store.update(recording.id) { it.copy(state = VoiceRecordingState.TRANSCRIBED) }
        assertTrue(store.pending().isEmpty())
        // Kept on disk: the success hand-off owns the delete, never the scan.
        assertTrue(store.audioFile(recording).isFile)
    }

    @Test
    fun `the store reports its own size for the manual-cleanup path`() {
        createWithAudio()
        assertTrue(store.totalBytes() >= 4096)
    }
}
