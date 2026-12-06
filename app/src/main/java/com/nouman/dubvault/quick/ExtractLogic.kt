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
     * Speech-finding pass (Phase 13): run FFmpeg's `silencedetect`
     * over the mono 16 kHz analysis copy and report the silence
     * intervals via the log. This REPLACES the sherpa-onnx Silero
     * VAD, whose constructor was the first native call of the old
     * pipeline and the proven killer on the owner's phone (v0.4.0
     * died at the stage, v0.4.1 died inside the constructor itself,
     * named by the substage breadcrumbs). FFmpeg is proven on that
     * phone (extraction passed in v0.4.0/v0.4.1), so the whole
     * speech-finding stage is now FFmpeg + pure Kotlin — zero
     * sherpa calls before Whisper.
     * Input flags precede -i because the analysis copy is raw
     * headerless float32 PCM.
     */
    fun silenceDetectArgs(monoPcm: String, noiseDb: Int = -40, minSilenceSec: Double = 0.6): Array<String> =
        arrayOf(
            "-hide_banner", "-nostdin",
            "-f", "f32le", "-ar", "16000", "-ac", "1",
            "-i", monoPcm,
            "-af", "silencedetect=noise=${noiseDb}dB:d=$minSilenceSec",
            "-f", "null", "-"
        )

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
 * Parser for FFmpeg `silencedetect` log lines (Phase 13).
 *
 * The filter logs lines like:
 *   [silencedetect @ 0x7f9c] silence_start: 12.3456
 *   [silencedetect @ 0x7f9c] silence_end: 15.6789 | silence_duration: 3.3333
 * A silence still running at end-of-stream produces a start with no
 * matching end; it is emitted with end = +∞ and the planner clips
 * it to the real duration. A stray end with no pending start is
 * ignored. Everything else in the log is ignored. Pure + JVM-tested.
 */
object SilenceParse {
    private val startRe = Regex("""silence_start:\s*([0-9]+(?:\.[0-9]+)?)""")
    private val endRe = Regex("""silence_end:\s*([0-9]+(?:\.[0-9]+)?)""")

    fun parse(output: String): List<Pair<Double, Double>> {
        val out = ArrayList<Pair<Double, Double>>()
        var pendingStart: Double? = null
        for (line in output.lineSequence()) {
            val s = startRe.find(line)
            if (s != null) {
                pendingStart = s.groupValues[1].toDouble()
                continue
            }
            val e = endRe.find(line)
            if (e != null) {
                val start = pendingStart
                if (start != null) {
                    out.add(start to e.groupValues[1].toDouble())
                    pendingStart = null
                }
            }
        }
        val tail = pendingStart
        if (tail != null) out.add(tail to Double.POSITIVE_INFINITY)
        return out
    }
}

/**
 * Speech-chunk planner (Phase 13) — the pure-Kotlin replacement for
 * the Silero VAD's segmentation half.
 *
 * Input: silence intervals (seconds, any order, may overlap, may
 * use +∞ as an open end) and the clip duration. Output: speech
 * chunks for transcription, built as:
 *  1. speech regions = the complement of the silences inside
 *     [0, duration]; regions shorter than [minSpeechSec] are
 *     dropped as blips (the old VAD also ignored <0.25 s speech);
 *  2. neighbouring regions are PACKED into one chunk while the
 *     packed span stays within [maxChunkSec] — chunk boundaries
 *     therefore land on silence boundaries wherever possible;
 *  3. a single region longer than [maxChunkSec] (a monologue with
 *     no pauses long enough to report) is split on a fixed
 *     [maxChunkSec] grid — the fallback when no usable silences
 *     exist at all, in which case the whole clip is one region and
 *     the output is a pure 30 s grid.
 * A chunk may span short silences it packed over; Whisper decodes
 * brief pauses inside a chunk without harm, and the wider slot
 * gives the dubbed line more room. Pure + JVM-tested.
 */
object SpeechChunks {
    data class Chunk(val startSec: Double, val endSec: Double)

    fun plan(
        silences: List<Pair<Double, Double>>,
        durationSec: Double,
        maxChunkSec: Double = 30.0,
        minSpeechSec: Double = 0.3
    ): List<Chunk> {
        if (durationSec <= 0.0 || maxChunkSec <= 0.0) return emptyList()
        // Normalise silences: clip to [0, duration], drop empties,
        // sort, merge overlapping/touching intervals.
        val clipped = silences.mapNotNull { (s, e) ->
            val cs = s.coerceIn(0.0, durationSec)
            val ce = e.coerceIn(0.0, durationSec)
            if (ce > cs) cs to ce else null
        }.sortedBy { it.first }
        val mergedSil = ArrayList<Pair<Double, Double>>()
        for (iv in clipped) {
            val last = mergedSil.lastOrNull()
            if (last != null && iv.first <= last.second) {
                mergedSil[mergedSil.lastIndex] = last.first to maxOf(last.second, iv.second)
            } else mergedSil.add(iv)
        }
        // Speech regions = complement of the silences.
        val regions = ArrayList<Pair<Double, Double>>()
        var cursor = 0.0
        for ((s, e) in mergedSil) {
            if (s - cursor >= minSpeechSec) regions.add(cursor to s)
            if (e > cursor) cursor = e
        }
        if (durationSec - cursor >= minSpeechSec) regions.add(cursor to durationSec)
        if (regions.isEmpty()) return emptyList()
        // Pack regions into chunks; grid-split over-long regions.
        val out = ArrayList<Chunk>()
        var i = 0
        while (i < regions.size) {
            val (rs, re) = regions[i]
            if (re - rs > maxChunkSec) {
                var s = rs
                var lastEnd = -1.0
                while (re - s > maxChunkSec) {
                    out.add(Chunk(s, s + maxChunkSec))
                    lastEnd = s + maxChunkSec
                    s += maxChunkSec
                }
                val rem = re - s
                when {
                    rem >= minSpeechSec -> out.add(Chunk(s, re))
                    // Tiny tail: fold it into the previous grid piece
                    // (the recogniser re-chunks at 30 s anyway).
                    lastEnd > 0.0 -> {
                        val prev = out.removeAt(out.lastIndex)
                        out.add(Chunk(prev.startSec, re))
                    }
                    else -> { /* region barely over the cap with a
                                 sub-blip tail and no prior piece —
                                 keep the whole region as one chunk */
                        out.add(Chunk(rs, re))
                    }
                }
                i++
            } else {
                var chunkEnd = re
                var j = i + 1
                while (j < regions.size && regions[j].second - rs <= maxChunkSec) {
                    chunkEnd = regions[j].second
                    j++
                }
                out.add(Chunk(rs, chunkEnd))
                i = j
            }
        }
        return out
    }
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
