package com.gotcha.audio

import kotlinx.serialization.Serializable

/**
 * Where a voice recording came from. Kept in the metadata so a recording
 * recovered after process death knows which screen should offer to retry it.
 */
@Serializable
enum class VoiceOrigin {
    /** Chat dictation (the composer microphone). */
    CHAT,

    /** Push-to-talk inside a voice call. */
    CALL_PTT,

    /** Hands-free (wake-word) listening inside a call. */
    CALL_HANDS_FREE,

    /** Voice typing in the assistive ball's companion panel. */
    BALL_PANEL,

    /** Audio found in the store without a sidecar (crash mid-write). */
    RECOVERED
}

@Serializable
enum class VoiceRecordingState {
    /** The mic is open and still writing [VoiceRecording.fileName]. */
    RECORDING,

    /** The recording is complete on disk, not transcribed yet. */
    READY,

    /** A transcription attempt is in flight. */
    TRANSCRIBING,

    /** The last attempt failed. The audio is still on disk. */
    FAILED,

    /** Transcription succeeded; the audio is kept until the handoff is confirmed. */
    TRANSCRIBED
}

/**
 * A durable, file-backed voice recording plus everything needed to retry its
 * transcription later: which provider/model/language it was captured for, how
 * many attempts were made, and why the last one failed.
 *
 * The audio lives next to the sidecar in [VoiceRecordingStore]; this object is
 * the `.json` half. [hasAudio] is false for Android `SpeechRecognizer` sessions,
 * which expose no audio stream at all — see [SttEngine].
 */
@Serializable
data class VoiceRecording(
    val id: String,
    val origin: VoiceOrigin,
    val fileName: String,
    val contentType: String = "audio/m4a",
    val createdAtMs: Long = 0L,
    val durationMs: Long = 0L,
    val provider: String = "",
    /**
     * The endpoint this recording was captured against, recorded for
     * diagnostics and to decide whether endpoint-specific metadata (such as
     * model) matches the current settings on retry. Retries always pair the
     * current settings endpoint with the current credentials.
     * Never a credential — the API key is not stored, only the URL.
     */
    val baseUrl: String = "",
    val model: String = "",
    val language: String = "",
    val state: VoiceRecordingState = VoiceRecordingState.RECORDING,
    val attempts: Int = 0,
    val partialTranscript: String = "",
    val failure: StoredFailure? = null,
    val hasAudio: Boolean = true
) {
    /** True once the recording reached a state a user can act on. */
    val isPending: Boolean
        get() = state == VoiceRecordingState.FAILED ||
            state == VoiceRecordingState.READY ||
            state == VoiceRecordingState.RECORDING ||
            (state == VoiceRecordingState.TRANSCRIBED && partialTranscript.isNotBlank())

    val isFailed: Boolean get() = state == VoiceRecordingState.FAILED
}
