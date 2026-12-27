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
        durationMs: Long = 0L,
        baseUrl: String = "",
        partialTranscript: String = ""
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
            baseUrl = baseUrl,
            model = model,
            language = language,
            state = if (hasAudio) VoiceRecordingState.RECORDING else VoiceRecordingState.READY,
            hasAudio = hasAudio,
            partialTranscript = partialTranscript
        )
        if (hasAudio) {
            val created = runCatching { audioFile(recording).createNewFile() }.getOrDefault(false)
            if (!created) {
                // No file means nowhere to put the audio: telling the caller
                // "recording" would hide the failure and leave a phantom entry.
                Log.w(TAG, "Could not create ${recording.fileName}")
                return@synchronized null
            }
        }
        write(recording)
        if (!sidecarFile(recording).isFile) {
            runCatching { audioFile(recording).delete() }
            return@synchronized null
        }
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
        val sidecars = root.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return@synchronized null
        // Fast path: the sidecar is named after the audio file (`<id>.<ext>.json`).
        val named = sidecars.firstOrNull { it.name.startsWith("$id.") }
            ?.let { read(it) }
        if (named?.id == id) return@synchronized named
        // Adopted files and names that are a prefix of another (memo.m4a vs
        // memo.m4a.wav): trust the id the metadata itself carries.
        sidecars.asSequence().mapNotNull { read(it) }.firstOrNull { it.id == id }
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
                recording.state == VoiceRecordingState.FAILED -> {
                    // A failure the user has not acted on yet. It is kept even
                    // when the file is gone or the recorder never started: the
                    // card explains it, and only Cancel may discard it.
                    write(
                        if (recording.failure != null) {
                            recording
                        } else {
                            // A FAILED entry with no reason on disk is still a
                            // failure the user must see and dismiss, so give it
                            // the honest one rather than a phantom silent card.
                            recording.copy(
                                failure = StoredFailure(
                                    type = if (recording.hasAudio) {
                                        SttFailureType.MISSING_AUDIO.name
                                    } else {
                                        SttFailureType.UNKNOWN.name
                                    },
                                    provider = recording.provider
                                )
                            )
                        }
                    )
                }
                recording.failure != null -> write(
                    recording.copy(state = VoiceRecordingState.FAILED)
                )
                recording.state == VoiceRecordingState.TRANSCRIBED && recording.partialTranscript.isNotBlank() ->
                    write(recording)
                else -> {
                    // Nothing was captured and nothing failed before the
                    // process died: there is no audio and no transcript to
                    // keep, so the metadata goes rather than a phantom card.
                    runCatching { sidecar.delete() }
                }
            }
        }

        root.listFiles { f -> f.isFile && f.extension.lowercase() in audioExtensions }
            .orEmpty()
            .filter { it.name !in claimed }
            .forEach { orphan ->
                if (orphan.length() == 0L) {
                    // A file reserved by a recorder that never wrote a sample
                    // and whose sidecar is gone: nothing to recover.
                    runCatching { orphan.delete() }
                    return@forEach
                }
                val recording = VoiceRecording(
                    // The file name is unique in the directory, so it is the
                    // id: two orphans with the same basename (`memo.m4a`,
                    // `memo.wav`) can never resolve to each other's audio.
                    id = orphan.name,
                    origin = VoiceOrigin.RECOVERED,
                    fileName = orphan.name,
                    contentType = contentTypeFor(orphan.extension),
                    createdAtMs = orphan.lastModified().takeIf { it > 0 } ?: clock(),
                    state = VoiceRecordingState.READY
                )
                write(recording)
            }

        // Bounded diagnostics: unreadable sidecars are useful for a while, but
        // they must not accumulate on the user's storage forever.
        pruneCorruptSidecars()

        root.listFiles { f -> f.isFile && f.name.endsWith(".json") && !f.name.endsWith(".tmp") }
            .orEmpty()
            .mapNotNull { read(it) }
            .sortedByDescending { it.createdAtMs }
    }

    /** Keeps the newest [MAX_CORRUPT_SIDECARS] unreadable sidecars; older ones are noise. */
    private fun pruneCorruptSidecars() {
        root.listFiles { f -> f.isFile && f.name.endsWith(".corrupt") }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_CORRUPT_SIDECARS)
            .forEach { runCatching { it.delete() } }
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
                failure = StoredFailure(
                    SttFailureType.UNKNOWN.name,
                    detail = "interrupted",
                    provider = recording.provider
                )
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
            failure = StoredFailure(
                recording.failure?.type ?: SttFailureType.UNKNOWN.name,
                detail = "interrupted",
                provider = recording.provider
            )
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

        /** Unreadable sidecars kept for diagnosis; the rest are pruned on scan. */
        private const val MAX_CORRUPT_SIDECARS = 5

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
