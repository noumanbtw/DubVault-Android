package com.nouman.dubvault.quick

/**
 * Pure, Android-free decision logic for Quick Mode media handling.
 *
 * Phase 11: extraction moved from the phone's MediaCodec (which died
 * silently on social-download files) to FFmpeg (ffmpegkit-maintained).
 * Everything in this file is plain Kotlin with zero Android imports so
 * it can be compiled and unit-tested on a desktop JVM against real
 * ffprobe fixtures — see TEST-REPORT.md Phase 11 for the nasty-file
 * test table that exercises [classify] and the command builders.
 */
object ExtractLogic {

    /** What a probe learned about a candidate file. */
    data class Probe(
        val durationSec: Double,
        val hasAudio: Boolean,
        val hasVideo: Boolean,
        val audioCodec: String = "",
        val videoCodec: String = "",
        val sampleRate: Int = 0,
        val channels: Int = 0
    )

    enum class Verdict {
        /** Known duration, has audio + video, within the limit. */
        PROCEED,
        /** Duration unknown (some social exports hide it) — proceed,
         *  but the extraction itself is hard-capped and the decoded
         *  length is re-checked afterwards. */
        PROCEED_CAPPED,
        NO_VIDEO,
        NO_AUDIO,
        TOO_LONG
    }

    fun classify(p: Probe, maxSec: Double): Verdict = when {
        !p.hasVideo -> Verdict.NO_VIDEO
        !p.hasAudio -> Verdict.NO_AUDIO
        p.durationSec > maxSec -> Verdict.TOO_LONG
        p.durationSec <= 0.0 -> Verdict.PROCEED_CAPPED
        else -> Verdict.PROCEED
    }

    /**
     * One FFmpeg invocation producing BOTH PCM files the pipeline
     * needs, as raw float32-LE (the exact layout MediaTools' block
     * helpers read):
     *  - [origPcm]: first audio stream at its native rate/channels
     *  - [monoPcm]: the same stream downmixed to mono 16 kHz (VAD/ASR)
     * The `-t` output cap makes an over-long or lying-duration file
     * stop at maxSec+2 instead of filling the disk / RAM.
     */
    fun extractArgs(input: String, origPcm: String, monoPcm: String, maxSec: Double): Array<String> {
        val cap = (maxSec + 2).toInt().toString()
        return arrayOf(
            "-hide_banner", "-nostdin", "-y",
            "-i", input,
            "-t", cap, "-map", "0:a:0", "-vn",
            "-acodec", "pcm_f32le", "-f", "f32le", origPcm,
            "-t", cap, "-map", "0:a:0", "-vn",
            "-ac", "1", "-ar", "16000",
            "-acodec", "pcm_f32le", "-f", "f32le", monoPcm
        )
    }

    /**
     * Final mux: original video stream copied untouched, the mixed
     * PCM file encoded to AAC. No MediaMuxer/MediaCodec involved —
     * the v0.2/v0.3 mux path was part of the same framework stack
     * that died on odd files.
     */
    fun muxArgs(videoIn: String, pcmIn: String, sampleRate: Int, channels: Int, out: String): Array<String> =
        arrayOf(
            "-hide_banner", "-nostdin", "-y",
            "-i", videoIn,
            "-f", "f32le", "-ar", sampleRate.toString(), "-ac", channels.toString(), "-i", pcmIn,
            "-map", "0:v:0", "-map", "1:a:0",
            "-c:v", "copy", "-c:a", "aac", "-b:a", "128k",
            "-movflags", "+faststart",
            out
        )
}

/**
 * Chunk planner for Whisper transcription (Phase 12).
 *
 * v0.4.0 died on the owner's phone at "Listening for speech" — the
 * first sherpa-onnx native stage. One hardening rule that falls out
 * of that: no recognizer pass may ever hold a long stretch of audio.
 * Transcription therefore runs in chunks of at most [MAX_CHUNK_SAMPLES]
 * (30 s of 16 kHz mono ≈ 1.9 MB of floats): the caller reads ONE
 * chunk from the on-disk PCM, creates a stream, decodes, releases
 * the stream, and only then moves to the next chunk — peak RAM is
 * bounded by the chunk size no matter how long the clip is.
 * Pure + JVM-testable, like everything else in this file.
 */
object AsrChunks {
    const val SAMPLE_RATE = 16_000
    const val MAX_CHUNK_SAMPLES = 30 * SAMPLE_RATE // 480_000

    /** Split [startSample, endSample) into consecutive
     *  [start, end) chunk ranges of at most [maxChunk] samples.
     *  An empty or inverted range plans to no chunks. */
    fun plan(startSample: Long, endSample: Long, maxChunk: Int = MAX_CHUNK_SAMPLES): List<Pair<Long, Long>> {
        if (endSample <= startSample || maxChunk <= 0) return emptyList()
        val out = ArrayList<Pair<Long, Long>>()
        var s = startSample
        while (s < endSample) {
            val e = minOf(endSample, s + maxChunk)
            out.add(s to e)
            s = e
        }
        return out
    }
}

/**
 * Heartbeat maths for the :dub pipeline process, kept pure so the
 * UI's dead-process detection is unit-testable: the pipeline writes
 * a stage file with a heartbeat timestamp on every stage change and
 * at least every few seconds inside long stages; if the UI sees
 * status "running" with a heartbeat older than the threshold, the
 * pipeline process is dead (native crash / LMK) and the UI offers
 * Resume with the last stage it reached.
 */
object StageHeartbeat {
    const val STALE_THRESHOLD_MS = 25_000L

    fun isDead(status: String?, heartbeatMs: Long, nowMs: Long, thresholdMs: Long = STALE_THRESHOLD_MS): Boolean =
        status == "running" && heartbeatMs > 0L && nowMs - heartbeatMs > thresholdMs
}
