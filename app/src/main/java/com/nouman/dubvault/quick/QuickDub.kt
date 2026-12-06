package com.nouman.dubvault.quick

import android.content.Context
import android.net.Uri
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min

/**
 * The Quick Mode pipeline — a whole dub on the phone, no PC:
 *
 *   video -> stream-decode audio TO DISK -> Silero VAD finds the speech
 *         -> Whisper-tiny transcribes each speech segment (source lang)
 *         -> Opus-MT translates it on-device
 *         -> Piper speaks it in the target language's own voice
 *         -> WSOLA fits each line into its original time slot
 *         -> mix on disk: original audio ducked to ~12% under each
 *            dubbed line (music/SFX stay audible; they are NOT
 *            separated on-device — the UI says exactly this)
 *         -> mux with the untouched video track
 *
 * Phase 10 hardening (the v0.2.0 crash): everything is disk-backed and
 * block-processed, every stage is wrapped so a failure comes back as a
 * [QuickException] carrying the STAGE NAME + the underlying reason, and
 * a breadcrumb ([crumb]) is written before each stage so that even a
 * native-level death leaves "it stopped at stage X" evidence behind
 * for the next launch. Blocking; run on a worker thread.
 */
class QuickDub(private val context: Context) {

    class QuickException(val stage: String, message: String, cause: Throwable? = null) :
        Exception("$stage: $message", cause)

    private data class Segment(val startSec: Double, val endSec: Double, var text: String = "")

    fun run(
        videoUri: Uri,
        pair: QuickModels.PairPack,
        workDir: File,
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit,
        crumb: (String) -> Unit = {},
        localFile: File? = null
    ): File {
        val root = QuickModels.root(context)
        if (!QuickModels.ready(context, pair)) {
            throw QuickException("Models", "Models for ${pair.label} are not downloaded yet.")
        }
        workDir.mkdirs()

        // Phase 11: when the caller staged a local file copy (the
        // :dub service always does), extraction + muxing run through
        // FFmpeg — software decoders, no device codec stack. The
        // legacy MediaCodec path remains only as a fallback for
        // devices FFmpeg's binaries do not cover (non-arm64/x86_64).
        val useFfmpeg = localFile != null && FfmpegMedia.available()
        var ffProbe: ExtractLogic.Probe? = null

        // ---- Stage: probe (duration BEFORE any decoding) ----
        stage("Reading the video", onStage, crumb)
        val info: MediaTools.VideoInfo
        if (useFfmpeg && localFile != null) {
            val p = try {
                FfmpegMedia.probe(localFile)
            } catch (e: FfmpegMedia.FfmpegException) {
                throw QuickException("Reading the video",
                    e.message + if (e.logTail.isNotEmpty()) "\n\n${e.logTail}" else "", e)
            } catch (e: Throwable) {
                throw QuickException("Reading the video", "Could not read that file: ${e.message}", e)
            }
            ffProbe = p
            when (ExtractLogic.classify(p, MAX_SECONDS)) {
                ExtractLogic.Verdict.NO_VIDEO ->
                    throw QuickException("Reading the video", "That file has no video track.")
                ExtractLogic.Verdict.NO_AUDIO ->
                    throw QuickException("Reading the video", "That video has no audio track to dub.")
                ExtractLogic.Verdict.TOO_LONG ->
                    throw QuickException("Reading the video",
                        "Quick Mode dubs clips up to ${MAX_SECONDS.toInt()} seconds on the phone — " +
                            "this one is ${p.durationSec.toInt()}s. Longer videos belong to Forge Link (PC).")
                else -> { /* PROCEED / PROCEED_CAPPED (cap enforced in extraction) */ }
            }
            info = MediaTools.VideoInfo(p.durationSec, p.hasAudio, p.hasVideo, p.audioCodec, p.sampleRate, p.channels)
        } else {
            info = try {
                MediaTools.probe(context, videoUri)
            } catch (e: Throwable) {
                throw QuickException("Reading the video", "Could not read that file: ${e.message}", e)
            }
            if (!info.hasVideo) throw QuickException("Reading the video", "That file has no video track.")
            if (!info.hasAudio) throw QuickException("Reading the video", "That video has no audio track to dub.")
            if (info.durationSec > MAX_SECONDS) throw QuickException(
                "Reading the video",
                "Quick Mode dubs clips up to ${MAX_SECONDS.toInt()} seconds on the phone — " +
                    "this one is ${info.durationSec.toInt()}s. Longer videos belong to Forge Link (PC).")
        }

        // ---- Stage: decode (FFmpeg software decode, or the legacy
        // streaming MediaCodec fallback; both capped + disk-backed) ----
        stage("Extracting the audio", onStage, crumb)
        val pcm = if (useFfmpeg && localFile != null && ffProbe != null) {
            val got = try {
                FfmpegMedia.extract(localFile, workDir, ffProbe, MAX_SECONDS)
            } catch (e: FfmpegMedia.FfmpegException) {
                throw QuickException("Extracting the audio",
                    e.message + if (e.logTail.isNotEmpty()) "\n\n${e.logTail}" else "", e)
            } catch (e: Throwable) {
                throw QuickException("Extracting the audio", "Extractor failed: ${e.message}", e)
            }
            // PROCEED_CAPPED case: the duration was hidden, extraction
            // was capped — if the decoded length still ran past the
            // limit, this clip is simply too long for Quick Mode.
            if (got.durationSec > MAX_SECONDS + 1.0) throw QuickException(
                "Extracting the audio",
                "This clip is longer than the Quick Mode limit (${MAX_SECONDS.toInt()}s) — " +
                    "the phone stopped instead of running out of memory. Longer videos belong to Forge Link (PC).")
            got
        } else try {
            MediaTools.decodeToFiles(context, videoUri, workDir, MAX_SECONDS) { sec ->
                onProgress((sec / MAX_SECONDS * 8).toInt().coerceIn(0, 8))
            }
        } catch (e: MediaTools.MediaException) {
            throw QuickException("Extracting the audio", e.message ?: "decode failed", e)
        } catch (e: OutOfMemoryError) {
            throw QuickException("Extracting the audio",
                "The phone ran out of memory decoding this file. Try a shorter or smaller clip.", e)
        } catch (e: Throwable) {
            throw QuickException("Extracting the audio", "Decoder failed: ${e.message}", e)
        }
        onProgress(10)

        // ---- Stage: VAD ----
        val segments = detectSpeech(root, pcm, onStage, crumb)
        if (segments.isEmpty()) throw QuickException("Listening for speech", "No speech was detected in this video.")
        onProgress(20)

        // ---- Stage: ASR ----
        transcribe(root, pcm, segments, pair.src, onStage, crumb)
        val spoken = segments.filter { it.text.isNotBlank() }
        if (spoken.isEmpty()) throw QuickException("Transcribing", "Speech was detected but nothing could be transcribed.")
        onProgress(40)

        // ---- Stages: translate + speak + mix (per segment, on disk) ----
        stage("Preparing the mix", onStage, crumb)
        val mixedFile = File(workDir, "mixed.pcm")
        try {
            MediaTools.copyFileStreaming(pcm.origFile, mixedFile)
        } catch (e: Throwable) {
            throw QuickException("Preparing the mix", "Could not stage the audio for mixing: ${e.message}", e)
        }

        val mtDir = File(root, pair.mtDir)
        val translator = try {
            crumb("Translating (loading Opus-MT)")
            MarianTranslator(mtDir, SpTokenizer(File(mtDir, "tokenizer.json")))
        } catch (e: Throwable) {
            throw QuickException("Translating",
                "The on-device translation engine failed to start: ${e.message}", e)
        }
        val tts = try {
            crumb("Speaking (loading Piper voice)")
            createTts(File(root, pair.voice.voiceDir), pair.voice)
        } catch (e: Throwable) {
            try { translator.close() } catch (e2: Exception) {}
            throw QuickException("Speaking", "The on-device voice failed to start: ${e.message}", e)
        }
        try {
            val sr = pcm.sampleRate
            val ch = pcm.channels
            val total = spoken.size
            var doneCount = 0
            RandomAccessFile(mixedFile, "rw").use { mixRaf ->
                RandomAccessFile(pcm.origFile, "r").use { origRaf ->
                    for (seg in spoken) {
                        stage("Translating to ${pair.voice.displayName}", onStage, crumb)
                        val translated = try {
                            translator.translate(seg.text)
                        } catch (e: Throwable) {
                            throw QuickException("Translating",
                                "Translation failed on line ${doneCount + 1}: ${e.message}", e)
                        }
                        if (translated.isBlank()) { doneCount++; continue }
                        stage("Speaking ${pair.voice.displayName} — line ${doneCount + 1} of $total", onStage, crumb)
                        val voice = try {
                            synthesize(tts, translated, sr)
                        } catch (e: Throwable) {
                            throw QuickException("Speaking",
                                "The voice engine failed on line ${doneCount + 1}: ${e.message}", e)
                        }
                        try {
                            placeVoice(mixRaf, origRaf, ch, sr, seg, voice, spoken, pcm.frames)
                        } catch (e: Throwable) {
                            throw QuickException("Mixing", "Failed placing line ${doneCount + 1}: ${e.message}", e)
                        }
                        doneCount++
                        onProgress(40 + (50.0 * doneCount / total).toInt())
                    }
                }
            }
            normalizePeak(mixedFile, ch, pcm.frames)
        } finally {
            try { translator.close() } catch (e: Exception) {}
            try { tts.release() } catch (e: Exception) {}
        }

        // ---- Stage: mux (FFmpeg stream-copy + AAC when available,
        // legacy MediaMuxer path only as the non-FFmpeg fallback) ----
        stage("Building the finished video", onStage, crumb)
        val outFile = File(context.cacheDir, "quickdub_${pair.code}_${System.currentTimeMillis()}.mp4")
        try {
            if (useFfmpeg && localFile != null) {
                FfmpegMedia.mux(localFile, mixedFile, pcm.sampleRate, pcm.channels, outFile)
            } else {
                MediaTools.muxFromFile(context, videoUri, mixedFile, pcm.sampleRate, pcm.channels, pcm.frames, outFile)
            }
        } catch (e: FfmpegMedia.FfmpegException) {
            throw QuickException("Building the finished video",
                e.message + if (e.logTail.isNotEmpty()) "\n\n${e.logTail}" else "", e)
        } catch (e: Throwable) {
            throw QuickException("Building the finished video", "Muxing failed: ${e.message}", e)
        }
        onProgress(100)
        onStage("Done")
        return outFile
    }

    private fun stage(name: String, onStage: (String) -> Unit, crumb: (String) -> Unit) {
        crumb(name)
        onStage("$name…")
    }

    // ------------------------------------------------------------------

    private fun detectSpeech(root: File, pcm: MediaTools.PcmFiles, onStage: (String) -> Unit, crumb: (String) -> Unit): List<Segment> {
        stage("Listening for speech", onStage, crumb)
        // Phase 12 substage breadcrumbs: v0.4.0 died somewhere inside
        // this stage on the owner's phone (the first sherpa-onnx
        // native call of the whole pipeline). Each risky native step
        // now gets a crumb BEFORE it runs, so a repeat death names
        // the substage — detector load vs scanning vs a specific
        // block — instead of just "Listening for speech".
        crumb("Listening for speech · loading detector")
        val vad = try {
            Vad(
                context.assets,
                VadModelConfig(
                    sileroVadModelConfig = SileroVadModelConfig(
                        model = File(root, "shared/silero_vad_v5.onnx").absolutePath,
                        threshold = 0.5f,
                        minSilenceDuration = 0.5f,
                        minSpeechDuration = 0.25f,
                        windowSize = 512,
                        maxSpeechDuration = 20f
                    ),
                    sampleRate = 16_000,
                    numThreads = 2,
                    provider = "cpu",
                    debug = false
                )
            )
        } catch (e: Throwable) {
            throw QuickException("Listening for speech", "The speech detector failed to start: ${e.message}", e)
        }
        crumb("Listening for speech · detector ready")
        val raw = ArrayList<Segment>()
        try {
            // Stream the mono file in 10 s blocks; feed 512-sample windows.
            val blockSamples = 160_000
            val totalMono = pcm.monoSamples
            var blockStart = 0L
            val window = 512
            while (blockStart < totalMono) {
                val count = min(blockSamples.toLong(), totalMono - blockStart).toInt()
                val block = MediaTools.readMonoRange(pcm.monoFile, blockStart, count)
                var i = 0
                while (i < block.size) {
                    val n = min(window, block.size - i)
                    val chunk = FloatArray(window)
                    block.copyInto(chunk, 0, i, i + n)
                    vad.acceptWaveform(chunk)
                    while (!vad.empty()) {
                        val seg = vad.front()
                        raw.add(Segment(seg.start / 16000.0, (seg.start + seg.samples.size) / 16000.0))
                        vad.pop()
                    }
                    i += n
                }
                blockStart += count
                crumb("Listening for speech · scanned ${blockStart / 16000}s of ${totalMono / 16000}s")
            }
            crumb("Listening for speech · finishing scan")
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                raw.add(Segment(seg.start / 16000.0, (seg.start + seg.samples.size) / 16000.0))
                vad.pop()
            }
        } catch (e: Throwable) {
            throw QuickException("Listening for speech", "The speech detector failed: ${e.message}", e)
        } finally {
            try { vad.release() } catch (e: Exception) {}
        }
        crumb("Listening for speech · scan complete (${raw.size} speech parts)")
        val merged = ArrayList<Segment>()
        for (s in raw.sortedBy { it.startSec }) {
            val last = merged.lastOrNull()
            if (last != null && s.startSec - last.endSec < 0.35) {
                merged[merged.lastIndex] = Segment(last.startSec, maxOf(last.endSec, s.endSec))
            } else merged.add(s)
        }
        val out = ArrayList<Segment>()
        for (s in merged) {
            var start = s.startSec
            while (s.endSec - start > 14.0) {
                out.add(Segment(start, start + 14.0))
                start += 14.0
            }
            if (s.endSec - start >= 0.3) out.add(Segment(start, s.endSec))
        }
        return out
    }

    private fun transcribe(root: File, pcm: MediaTools.PcmFiles, segments: List<Segment>, srcLang: String, onStage: (String) -> Unit, crumb: (String) -> Unit) {
        stage("Transcribing", onStage, crumb)
        // Phase 12: substage crumbs around the model load (the second
        // unproven native step — a ~103 MB int8 Whisper pair), then
        // CHUNKED transcription via [AsrChunks]: no recognizer pass
        // ever sees more than 30 s of audio, each chunk gets its own
        // stream which is released before the next chunk is read, so
        // peak RAM stays bounded by one chunk regardless of clip or
        // segment length.
        crumb("Transcribing · loading Whisper model")
        val shared = File(root, "shared")
        val recognizer = try {
            OfflineRecognizer(
                context.assets,
                OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80, dither = 0f),
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = File(shared, "tiny-encoder.int8.onnx").absolutePath,
                            decoder = File(shared, "tiny-decoder.int8.onnx").absolutePath,
                            language = srcLang,
                            task = "transcribe",
                            tailPaddings = 1000,
                            enableTokenTimestamps = false,
                            enableSegmentTimestamps = false
                        ),
                        tokens = File(shared, "tiny-tokens.txt").absolutePath,
                        // Phase 12: 4 -> 2 threads. Whisper-tiny is
                        // small; halving the thread pool lowers the
                        // peak memory/CPU spike of each decode on a
                        // phone that is also carrying FFmpeg + the
                        // VAD/TTS native libs in the same process.
                        numThreads = 2,
                        provider = "cpu",
                        debug = false
                    )
                )
            )
        } catch (e: Throwable) {
            throw QuickException("Transcribing", "The speech recogniser failed to start: ${e.message}", e)
        }
        crumb("Transcribing · model ready")
        try {
            segments.forEachIndexed { idx, seg ->
                onStage("Transcribing — line ${idx + 1} of ${segments.size}…")
                val a = (seg.startSec * 16000).toLong().coerceIn(0, pcm.monoSamples)
                val b = (seg.endSec * 16000).toLong().coerceIn(a, pcm.monoSamples)
                if (b - a < 1600) return@forEachIndexed
                val chunks = AsrChunks.plan(a, b)
                val parts = ArrayList<String>()
                chunks.forEachIndexed { ci, (cs, ce) ->
                    crumb("Transcribing · line ${idx + 1} of ${segments.size}, part ${ci + 1} of ${chunks.size}")
                    // One chunk in memory at a time; the stream is
                    // released before the next chunk is even read.
                    val slice = MediaTools.readMonoRange(pcm.monoFile, cs, (ce - cs).toInt())
                    try {
                        val stream = recognizer.createStream()
                        try {
                            stream.acceptWaveform(slice, 16_000)
                            recognizer.decode(stream)
                            val t = recognizer.getResult(stream).text.trim()
                            if (t.isNotEmpty()) parts.add(t)
                        } finally {
                            stream.release()
                        }
                    } catch (e: Throwable) {
                        throw QuickException("Transcribing",
                            "Recognition failed on line ${idx + 1}, part ${ci + 1}: ${e.message}", e)
                    }
                }
                seg.text = parts.joinToString(" ").trim()
            }
            crumb("Transcribing · done")
        } finally {
            try { recognizer.release() } catch (e: Exception) {}
        }
    }

    private fun createTts(voiceDir: File, voice: QuickModels.VoicePack): OfflineTts {
        return OfflineTts(
            context.assets,
            OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = File(voiceDir, voice.voiceModel).absolutePath,
                        lexicon = "",
                        tokens = File(voiceDir, "tokens.txt").absolutePath,
                        dataDir = File(voiceDir, "espeak-ng-data").absolutePath,
                        dictDir = "",
                        noiseScale = 0.667f,
                        noiseScaleW = 0.8f,
                        lengthScale = 1.0f
                    ),
                    numThreads = 2,
                    provider = "cpu",
                    debug = false
                ),
                ruleFsts = "",
                ruleFars = "",
                maxNumSentences = 1
            )
        )
    }

    /** Generate the voice for one line (long lines are split on sentence ends). */
    private fun synthesize(tts: OfflineTts, text: String, targetSr: Int): FloatArray {
        val chunks = splitForTts(text)
        val ttsSr = tts.sampleRate()
        val parts = ArrayList<FloatArray>()
        for (c in chunks) {
            val audio = tts.generate(c, 0, 1.0f)
            if (audio.samples.isNotEmpty()) parts.add(audio.samples)
        }
        if (parts.isEmpty()) return FloatArray(0)
        val gap = FloatArray(ttsSr / 8)
        var total = 0
        for (p in parts) total += p.size
        total += gap.size * (parts.size - 1)
        val joined = FloatArray(total)
        var pos = 0
        parts.forEachIndexed { i, p ->
            if (i > 0) { gap.copyInto(joined, pos); pos += gap.size }
            p.copyInto(joined, pos); pos += p.size
        }
        return MediaTools.resampleMono(joined, ttsSr, targetSr)
    }

    private fun splitForTts(text: String): List<String> {
        if (text.length <= 240) return listOf(text)
        val out = ArrayList<String>()
        var current = StringBuilder()
        for (part in text.split(Regex("(?<=[.!?…])\\s+"))) {
            if (current.length + part.length > 240 && current.isNotEmpty()) {
                out.add(current.toString()); current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(part)
        }
        if (current.isNotEmpty()) out.add(current.toString())
        return out.ifEmpty { listOf(text) }
    }

    /**
     * Fit the voice into the segment's slot and apply it to the mixed
     * file in place, block by block: for the affected frame range,
     *   new = orig * duckEnvelope + (oldMixed - orig) + voice
     * which is the v0.2.0 mix math (original ducked to 0.12 under the
     * voice, earlier voices untouched) applied per segment.
     */
    private fun placeVoice(
        mixRaf: RandomAccessFile, origRaf: RandomAccessFile,
        channels: Int, sr: Int,
        seg: Segment, voiceIn: FloatArray, all: List<Segment>, totalFrames: Long
    ) {
        if (voiceIn.isEmpty()) return
        val startFrame = (seg.startSec * sr).toLong()
        val slotFrames = ((seg.endSec - seg.startSec) * sr).toLong()
        val nextStart = all.firstOrNull { it.startSec > seg.startSec }?.startSec ?: (seg.endSec + 1.0)
        val allowanceEnd = min(nextStart - 0.05, seg.endSec + 0.4 * (seg.endSec - seg.startSec))
        val allowedFrames = maxOf(slotFrames, ((allowanceEnd - seg.startSec) * sr).toLong())
        var voice = voiceIn
        val rate = voice.size.toDouble() / maxOf(1L, allowedFrames)
        if (rate > 1.02 || rate < 0.85) {
            voice = MediaTools.wsola(voice, rate.coerceIn(0.80, 1.35), sr)
        }
        if (voice.size > allowedFrames) {
            voice = voice.copyOf(allowedFrames.toInt())
            val fade = min(voice.size, (0.03 * sr).toInt())
            for (i in 0 until fade) {
                voice[voice.size - 1 - i] *= i.toFloat() / fade
            }
        }
        val ramp = (0.02 * sr).toLong()
        val rangeStart = maxOf(0L, startFrame - ramp)
        val rangeEnd = min(totalFrames, startFrame + voice.size + ramp)
        var frame = rangeStart
        val blockFrames = 8192
        while (frame < rangeEnd) {
            val n = min(blockFrames.toLong(), rangeEnd - frame).toInt()
            val orig = MediaTools.readBlock(origRaf, frame, n, channels)
            val mixed = MediaTools.readBlock(mixRaf, frame, n, channels)
            for (f in 0 until n) {
                val gFrame = frame + f
                val g = when {
                    gFrame < startFrame -> 1f - 0.88f * (gFrame - (startFrame - ramp)).toFloat() / ramp
                    gFrame >= startFrame + voice.size -> 0.12f + 0.88f * (gFrame - (startFrame + voice.size)).toFloat() / ramp
                    else -> 0.12f
                }
                val vIdx = gFrame - startFrame
                val v = if (vIdx >= 0 && vIdx < voice.size) voice[vIdx.toInt()] else 0f
                val base = f * channels
                for (c in 0 until channels) {
                    val o = orig[base + c]
                    mixed[base + c] = o * g + (mixed[base + c] - o) + v
                }
            }
            MediaTools.writeBlock(mixRaf, frame, mixed, channels)
            frame += n
        }
    }

    /** Two-pass peak normalisation over the mixed file (block-wise). */
    private fun normalizePeak(mixedFile: File, channels: Int, totalFrames: Long) {
        var peak = 0f
        RandomAccessFile(mixedFile, "r").use { raf ->
            var frame = 0L
            val blockFrames = 16384
            while (frame < totalFrames) {
                val n = min(blockFrames.toLong(), totalFrames - frame).toInt()
                val data = MediaTools.readBlock(raf, frame, n, channels)
                for (v in data) { val a = kotlin.math.abs(v); if (a > peak) peak = a }
                frame += n
            }
        }
        if (peak > 0.98f) {
            val scale = 0.98f / peak
            RandomAccessFile(mixedFile, "rw").use { raf ->
                var frame = 0L
                val blockFrames = 16384
                while (frame < totalFrames) {
                    val n = min(blockFrames.toLong(), totalFrames - frame).toInt()
                    val data = MediaTools.readBlock(raf, frame, n, channels)
                    for (i in data.indices) data[i] *= scale
                    MediaTools.writeBlock(raf, frame, data, channels)
                    frame += n
                }
            }
        }
    }

    companion object {
        const val MAX_SECONDS = 150.0
    }
}
