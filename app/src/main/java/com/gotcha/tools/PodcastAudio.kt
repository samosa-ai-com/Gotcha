package com.gotcha.tools

import java.io.File

/**
 * Pure helpers for podcast synthesis: script chunking and WAV header parsing.
 *
 * Kept free of Android types so the logic that decides how a script is split
 * and how long the synthesized audio actually is can be tested on the JVM.
 * [PodcastTool] owns everything with side effects.
 */
object PodcastAudio {

    /** RIFF header (12) + minimal fmt chunk (24) + data chunk header (8). */
    private const val MIN_WAV_BYTES = 44
    private const val RIFF_HEADER_BYTES = 12
    private const val CHUNK_HEADER_BYTES = 8
    private const val FMT_CHUNK_MIN_BYTES = 16
    private const val MILLIS_PER_SECOND = 1000L

    private val SENTENCE_BREAK = Regex("(?<=[.!?])\\s+")

    /**
     * Splits [text] into chunks of at most [maxChars], breaking at sentence
     * boundaries so the TTS engine never receives a half sentence — a cut
     * mid-sentence is audible as a dropped word at every segment join.
     *
     * A single sentence longer than [maxChars] (rare, but a model can produce
     * one) is split at the last word boundary that fits, and as a hard cut only
     * when even one word does not fit.
     */
    fun chunk(text: String, maxChars: Int): List<String> {
        require(maxChars > 0) { "maxChars must be positive" }
        val sentences = text.trim().split(SENTENCE_BREAK).filter { it.isNotBlank() }
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (sentence in sentences) {
            for (piece in splitOversize(sentence, maxChars)) {
                if (current.isNotEmpty() && current.length + 1 + piece.length > maxChars) {
                    chunks.add(current.toString())
                    current.setLength(0)
                }
                if (current.isNotEmpty()) current.append(' ')
                current.append(piece)
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks
    }

    /** [sentence] as-is when it fits, otherwise word-boundary pieces of at most [maxChars]. */
    private fun splitOversize(sentence: String, maxChars: Int): List<String> {
        if (sentence.length <= maxChars) return listOf(sentence)
        val pieces = mutableListOf<String>()
        var rest = sentence
        while (rest.length > maxChars) {
            val cut = rest.lastIndexOf(' ', maxChars).takeIf { it > 0 } ?: maxChars
            pieces.add(rest.take(cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) pieces.add(rest)
        return pieces
    }

    /**
     * What a WAV header says about its audio. Parsed from the file itself
     * rather than assumed, because TTS providers return whatever sample rate
     * they like (16, 24 or 44.1 kHz have all been seen) and a guessed rate
     * would make every duration estimate off by that ratio.
     */
    data class WavInfo(
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val byteRate: Int,
        val dataBytes: Long
    ) {
        val durationMs: Long get() = if (byteRate > 0) dataBytes * MILLIS_PER_SECOND / byteRate else 0L
    }

    /**
     * Parses [bytes] as a RIFF/WAVE file by walking its chunks — the fmt and
     * data chunks are not at fixed offsets in every real-world WAV (a LIST or
     * fact chunk can precede them). Returns null for anything that is not a
     * well-formed WAV, which is how [PodcastTool] detects a TTS endpoint that
     * answered with JSON, MP3 or an HTML error page instead of the requested
     * WAV.
     */
    @Suppress("ReturnCount")
    fun wavInfo(bytes: ByteArray): WavInfo? {
        if (bytes.size < MIN_WAV_BYTES) return null
        if (!bytes.ascii(0, "RIFF") || !bytes.ascii(8, "WAVE")) return null

        var offset = RIFF_HEADER_BYTES.toLong()
        var info: WavInfo? = null
        var dataBytes = -1L
        while (offset + CHUNK_HEADER_BYTES <= bytes.size.toLong()) {
            val idx = offset.toInt()
            val chunkSize = bytes.leInt(idx + 4).toLong() and 0xFFFFFFFFL
            when {
                bytes.ascii(idx, "fmt ") && chunkSize >= FMT_CHUNK_MIN_BYTES &&
                    offset + CHUNK_HEADER_BYTES + FMT_CHUNK_MIN_BYTES <= bytes.size.toLong() -> {
                    val body = idx + CHUNK_HEADER_BYTES
                    info = WavInfo(
                        sampleRate = bytes.leInt(body + 4),
                        channels = bytes.leShort(body + 2),
                        bitsPerSample = bytes.leShort(body + 14),
                        byteRate = bytes.leInt(body + 8),
                        dataBytes = 0L
                    )
                }
                bytes.ascii(idx, "data") -> {
                    // A streamed WAV may declare a bogus size (0 or 0xFFFFFFFF);
                    // what actually arrived is the honest answer.
                    val remaining = bytes.size.toLong() - offset - CHUNK_HEADER_BYTES
                    dataBytes = if (chunkSize in 1..remaining) chunkSize else remaining
                    // For a streamed data chunk declared as 0xFFFFFFFF, stop walking
                    // here without rejecting it as a truncated non-data chunk.
                    if (chunkSize == STREAMED_DATA_SIZE) break
                }
            }
            // Validate cursor advancement in Long before narrowing to Int; hostile
            // sizes like 0xFFFFFFF8 otherwise wrap to 0 and hang forever.
            offset = nextChunkOffset(offset, chunkSize, bytes.size) ?: return null
        }
        val fmt = info ?: return null
        if (dataBytes < 0 || fmt.byteRate <= 0 || fmt.sampleRate <= 0) return null
        return fmt.copy(dataBytes = dataBytes)
    }

    /** [wavInfo] for a file already on disk. */
    fun wavInfo(file: File): WavInfo? = runCatching { wavInfo(file.readBytes()) }.getOrNull()

    /**
     * Returns [wav] with [durationMs] of PCM silence appended to its data
     * chunk, both size fields patched to match.
     *
     * This is how a pause lands between dialogue turns: extending the turn's
     * own audio instead of emitting a separate silence file means the joiner
     * sees one input per turn instead of two, there is no extra re-encode
     * boundary for a seam to appear at, and the silence matches the speech's
     * sample rate and channel count by construction. A declared data size that
     * was lying (streamed WAVs write 0 or -1) is replaced with the honest
     * value while we are here.
     *
     * Returns null when [wav] is not a well-formed WAV — callers that already
     * validated with [wavInfo] can treat that as "keep the original".
     */
    @Suppress("ReturnCount")
    fun appendSilence(wav: ByteArray, durationMs: Long): ByteArray? {
        if (durationMs <= 0) return wav
        val info = wavInfo(wav) ?: return null

        var offset = RIFF_HEADER_BYTES.toLong()
        var dataHeader = -1
        while (offset + CHUNK_HEADER_BYTES <= wav.size.toLong()) {
            val idx = offset.toInt()
            if (wav.ascii(idx, "data")) {
                dataHeader = idx
                break
            }
            val chunkSize = wav.leInt(idx + 4).toLong() and 0xFFFFFFFFL
            offset = nextChunkOffset(offset, chunkSize, wav.size) ?: return null
        }
        if (dataHeader < 0) return null

        val frameBytes = info.channels * (info.bitsPerSample / BITS_PER_BYTE)
        if (frameBytes <= 0) return null
        val rawExtra = durationMs * info.byteRate / MILLIS_PER_SECOND
        if (rawExtra < 0L || rawExtra > Int.MAX_VALUE) return null
        val extra = (rawExtra - rawExtra % frameBytes).toInt()
        val dataEndLong = dataHeader.toLong() + CHUNK_HEADER_BYTES + info.dataBytes
        if (dataEndLong < 0L || dataEndLong > wav.size.toLong()) return null
        val dataEnd = dataEndLong.toInt()
        val outSizeLong = wav.size.toLong() + extra
        if (outSizeLong > Int.MAX_VALUE) return null

        val out = ByteArray(outSizeLong.toInt())
        wav.copyInto(out, 0, 0, dataEnd)
        // The gap itself is already zeros; only the region after it needs copying.
        wav.copyInto(out, dataEnd + extra, dataEnd, wav.size)
        out.patchLe32(dataHeader + 4, (info.dataBytes + extra).toInt())
        out.patchLe32(4, out.size - CHUNK_HEADER_BYTES)
        return out
    }

    /** Overflow-safe word-aligned chunk step; returns null on wrap or when past EOF. */
    private fun nextChunkOffset(offset: Long, chunkSize: Long, totalSize: Int): Long? {
        if (chunkSize < 0L) return null
        val padded = chunkSize + (chunkSize and 1L)
        val next = offset + CHUNK_HEADER_BYTES + padded
        return if (next <= offset || next > totalSize.toLong()) null else next
    }

    private fun ByteArray.patchLe32(offset: Int, value: Int) {
        repeat(4) { this[offset + it] = ((value shr (BITS_PER_BYTE * it)) and 0xFF).toByte() }
    }

    private const val BITS_PER_BYTE = 8
    private const val STREAMED_DATA_SIZE = 0xFFFFFFFFL

    private fun ByteArray.ascii(offset: Int, expected: String): Boolean {
        if (offset + expected.length > size) return false
        return expected.withIndex().all { (i, c) -> this[offset + i] == c.code.toByte() }
    }

    private fun ByteArray.leShort(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.leInt(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)
}
