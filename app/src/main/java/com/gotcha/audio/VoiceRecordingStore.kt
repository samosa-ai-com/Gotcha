package com.gotcha.audio

import android.content.Context
import android.util.Log
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Durable home for voice recordings: `<filesDir>/voice_recordings/`, never the
 * cache directory (Android may clear it at any time) and never a call's working
 * directory (deleted when the call ends).
 *
 * Every recording is an audio file plus a `<same-name>.json` sidecar holding
 * [VoiceRecording]. Writes are atomic (temp file + rename), so a crash leaves
 * either the old sidecar or the new one, never half of each. Failures are kept
 * until the user retries successfully or explicitly cancels — nothing here ages
 * a recording out or deletes a failed one.
 */
class VoiceRecordingStore(
    context: Context,
    private val root: File = File(context.filesDir, DIR_NAME),
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val lock = Any()

    /** Where the audio and sidecars live. Exposed for diagnostics and tests. */
    val directory: File get() = root

    /**
     * Starts a new recording and reserves its file name. The caller writes the
     * audio into [audioFile]; the sidecar exists first so a crash between
     * "recorder opened" and "first sample" is still recoverable.
     */
    fun create(
        origin: VoiceOrigin,
        provider: AudioProvider,
        model: String,
        language: String,
        contentType: String = "audio/m4a",
        hasAudio: Boolean = true,
        durationMs: Long = 0L
    ): VoiceRecording? = synchronized(lock) {
        ensureDirectory() ?: return@synchronized null
        if (hasAudio && !hasFreeSpace(MIN_FREE_BYTES)) {
            Log.w(TAG, "Not enough free space to start a voice recording")
            return@synchronized null
        }
        val now = clock()
        val id = "${origin.name.lowercase()}_${now}_${UUID.randomUUID().toString().take(8)}"
        val extension = extensionFor(contentType)
        val recording = VoiceRecording(
            id = id,
            origin = origin,
            fileName = "$id.$extension",
            contentType = contentType,
            createdAtMs = now,
            durationMs = durationMs,
            provider = provider.name,
            model = model,
            language = language,
            state = if (hasAudio) VoiceRecordingState.RECORDING else VoiceRecordingState.READY,
            hasAudio = hasAudio
        )
        if (hasAudio) {
            runCatching { audioFile(recording).createNewFile() }
                .onFailure { Log.w(TAG, "Could not create recording file", it) }
        }
        write(recording)
        recording
    }

    fun audioFile(recording: VoiceRecording): File = File(root, recording.fileName)

    fun sidecarFile(recording: VoiceRecording): File = File(root, "${recording.fileName}.json")

    fun save(recording: VoiceRecording): VoiceRecording = synchronized(lock) {
        write(recording)
        recording
    }

    fun update(id: String, block: (VoiceRecording) -> VoiceRecording): VoiceRecording? =
        synchronized(lock) {
            val current = load(id) ?: return@synchronized null
            val updated = block(current)
            write(updated)
            updated
        }

    fun load(id: String): VoiceRecording? = synchronized(lock) {
        val sidecar = root.listFiles { f -> f.isFile && f.name.startsWith("$id.") && f.name.endsWith(".json") }
            ?.firstOrNull() ?: return@synchronized null
        read(sidecar)
    }

    /** Every recording currently on disk, newest first. Corrupt sidecars are skipped. */
    fun list(): List<VoiceRecording> = synchronized(lock) {
        root.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.endsWith(".tmp") }
            .orEmpty()
            .mapNotNull { read(it) }
            .sortedByDescending { it.createdAtMs }
    }

    /** Deletes a recording's audio and sidecar. The only way a recording is discarded. */
    fun delete(recording: VoiceRecording) = synchronized(lock) {
        runCatching { audioFile(recording).delete() }
        runCatching { sidecarFile(recording).delete() }
        Unit
    }

    fun delete(id: String) = synchronized(lock) {
        load(id)?.let { delete(it) }
        Unit
    }

    /**
     * Startup scan. Keeps every recoverable recording, rebuilds missing
     * sidecars from the audio that is there, retires interrupted states, and
     * drops only entries that have neither audio nor metadata worth showing.
     *
     * Returns the recordings that survived, newest first.
     */
    fun recover(): List<VoiceRecording> = synchronized(lock) {
        if (!root.isDirectory && ensureDirectory() == null) return@synchronized emptyList()

        // A temp file is a write that never finished; the rename is atomic, so
        // the real sidecar (or none) is still authoritative.
        root.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }?.forEach { it.delete() }

        val audioExtensions = AUDIO_EXTENSIONS
        val sidecars = root.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        val claimed = mutableSetOf<String>()

        sidecars.forEach { sidecar ->
            val recording = read(sidecar)
            if (recording == null) {
                // Corrupt JSON: keep the bytes for diagnosis, rebuild from audio.
                runCatching { sidecar.renameTo(File(root, sidecar.name + ".corrupt")) }
                return@forEach
            }
            val audio = audioFile(recording)
            claimed += recording.fileName
            when {
                !recording.hasAudio -> write(retireRecognizerRecording(recording))
                audio.isFile && audio.length() > 0 -> write(settle(recording))
                else -> {
                    // Nothing was ever captured for this entry: a recorder that
                    // failed before the first sample, or an entry whose audio was
                    // removed outside the app. Keep a failure only when a
                    // transcript attempt was already made.
                    val wasTranscribed = recording.attempts > 0 ||
                        recording.state == VoiceRecordingState.TRANSCRIBING
                    if (wasTranscribed) {
                        write(
                            recording.copy(
                                state = VoiceRecordingState.FAILED,
                                failure = StoredFailure(SttFailureType.MISSING_AUDIO.name)
                            )
                        )
                    } else {
                        // The recorder never wrote a byte and no transcript was
                        // ever attempted: there is nothing to tell the user.
                        runCatching { sidecar.delete() }
                    }
                }
            }
        }

        root.listFiles { f -> f.isFile && f.extension.lowercase() in audioExtensions }
            .orEmpty()
            .filter { it.name !in claimed && it.length() > 0 }
            .forEach { orphan ->
                val recording = VoiceRecording(
                    id = orphan.nameWithoutExtension,
                    origin = VoiceOrigin.RECOVERED,
                    fileName = orphan.name,
                    contentType = contentTypeFor(orphan.extension),
                    createdAtMs = orphan.lastModified().takeIf { it > 0 } ?: clock(),
                    state = VoiceRecordingState.READY
                )
                write(recording)
            }

        root.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.endsWith(".tmp") }
            .orEmpty()
            .mapNotNull { read(it) }
            .sortedByDescending { it.createdAtMs }
    }

    /** Recordings a screen should offer to retry or cancel: failed, or ready but unsent. */
    fun pending(origins: Set<VoiceOrigin>? = null): List<VoiceRecording> = synchronized(lock) {
        root.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.endsWith(".tmp") }
            .orEmpty()
            .mapNotNull { read(it) }
            .filter { it.isPending && (origins == null || it.origin in origins) }
            .sortedByDescending { it.createdAtMs }
    }

    /** Bytes used by the store, for the size warning in settings/diagnostics. */
    fun totalBytes(): Long = synchronized(lock) {
        root.listFiles().orEmpty().filter { it.isFile }.sumOf { it.length() }
    }

    fun freeBytes(): Long = root.usableSpace

    fun hasFreeSpace(required: Long): Boolean = root.usableSpace > required

    private fun ensureDirectory(): File? {
        if (root.isDirectory) return root
        return if (root.mkdirs() || root.isDirectory) {
            root
        } else {
            Log.w(TAG, "Could not create ${root.absolutePath}")
            null
        }
    }

    private fun read(sidecar: File): VoiceRecording? = runCatching {
        json.decodeFromString<VoiceRecording>(sidecar.readText())
    }.onFailure {
        Log.w(TAG, "Unreadable recording metadata ${sidecar.name}", it)
    }.getOrNull()

    private fun write(recording: VoiceRecording) {
        ensureDirectory() ?: return
        val sidecar = sidecarFile(recording)
        val temp = File(root, "${sidecar.name}.tmp")
        runCatching {
            temp.writeText(json.encodeToString(recording))
            if (!temp.renameTo(sidecar)) {
                sidecar.delete()
                if (!temp.renameTo(sidecar)) error("rename failed")
            }
        }.onFailure {
            Log.w(TAG, "Could not save recording metadata ${sidecar.name}", it)
            runCatching { temp.delete() }
        }
    }

    /** A completed or in-flight recording found at startup: recording was interrupted. */
    private fun settle(recording: VoiceRecording): VoiceRecording = when (recording.state) {
        VoiceRecordingState.RECORDING ->
            recording.copy(state = VoiceRecordingState.READY)
        VoiceRecordingState.TRANSCRIBING ->
            recording.copy(
                state = VoiceRecordingState.FAILED,
                failure = StoredFailure(SttFailureType.UNKNOWN.name, detail = "interrupted")
            )
        else -> recording
    }

    /**
     * Android `SpeechRecognizer` sessions have no audio stream; a READY entry
     * for one can never be transcribed, so it becomes a plain failure the user
     * can re-record from or cancel.
     */
    private fun retireRecognizerRecording(recording: VoiceRecording): VoiceRecording = when {
        recording.state == VoiceRecordingState.TRANSCRIBED -> recording
        recording.failure != null && recording.state == VoiceRecordingState.FAILED -> recording
        else -> recording.copy(
            state = VoiceRecordingState.FAILED,
            failure = StoredFailure(recording.failure?.type ?: SttFailureType.UNKNOWN.name, detail = "interrupted")
        )
    }

    companion object {
        private const val TAG = "VoiceRecordingStore"

        /** Under `filesDir`, so Android's cache trimming can never touch a recording. */
        const val DIR_NAME = "voice_recordings"

        /** Refuse to start a recording with less room than this. */
        const val MIN_FREE_BYTES = 32L * 1024 * 1024

        /** A single recording is capped here; the recorder stops cleanly before it. */
        const val MAX_RECORDING_BYTES = 200L * 1024 * 1024

        private val AUDIO_EXTENSIONS = setOf("m4a", "wav", "mp4", "aac", "mp3", "ogg", "opus", "flac")

        fun extensionFor(contentType: String): String = when (contentType.substringBefore(';').trim()) {
            "audio/wav", "audio/wave", "audio/x-wav" -> "wav"
            "audio/mp4" -> "mp4"
            "audio/aac" -> "aac"
            "audio/mpeg" -> "mp3"
            "audio/ogg" -> "ogg"
            "audio/flac" -> "flac"
            else -> "m4a"
        }

        fun contentTypeFor(extension: String): String = when (extension.lowercase()) {
            "wav" -> "audio/wav"
            "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mpeg"
            "ogg" -> "audio/ogg"
            "flac" -> "audio/flac"
            "opus" -> "audio/ogg"
            else -> "audio/m4a"
        }
    }
}
