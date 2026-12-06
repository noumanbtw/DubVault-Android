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
import kotlin.math.min

/**
 * The Quick Mode pipeline — a whole dub on the phone, no PC:
 *
 *   video -> decode audio -> Silero VAD finds the speech
 *         -> Whisper-tiny transcribes each speech segment (English)
 *         -> Opus-MT translates it on-device
 *         -> Piper speaks it in the target language's own voice
 *         -> WSOLA fits each line into its original time slot
 *         -> mix: original audio ducked to ~12% under each dubbed line
 *            (music/SFX stay audible; they are NOT separated on-device —
 *            the UI says exactly this before you start)
 *         -> mux with the untouched video track
 *
 * Blocking; run on a worker thread. Progress arrives via [onStage].
 */
class QuickDub(private val context: Context) {

    class QuickException(message: String) : Exception(message)

    private data class Segment(val startSec: Double, val endSec: Double, var text: String = "")

    fun run(
        videoUri: Uri,
        pack: QuickModels.LangPack,
        onStage: (String) -> Unit,
        onProgress: (Int) -> Unit
    ): File {
        val root = QuickModels.root(context)
        if (!QuickModels.ready(context, pack)) throw QuickException("Models for ${pack.displayName} are not downloaded yet.")

        onStage("Reading the video…")
        val info = MediaTools.probe(context, videoUri)
        if (!info.hasVideo) throw QuickException("That file has no video track.")
        if (!info.hasAudio) throw QuickException("That video has no audio track to dub.")
        if (info.durationSec > MAX_SECONDS) throw QuickException(
            "Quick Mode dubs clips up to ${MAX_SECONDS.toInt()} seconds on the phone — this one is ${info.durationSec.toInt()}s. Longer videos belong to Forge Link (PC)."
        )

        onStage("Extracting the audio…")
        val orig = MediaTools.decodeAudio(context, videoUri)
            ?: throw QuickException("Could not decode the video's audio.")
        val mono16k = MediaTools.toMono16k(orig)
        onProgress(10)

        val segments = detectSpeech(root, mono16k, onStage)
        if (segments.isEmpty()) throw QuickException("No speech was detected in this video.")
        onProgress(20)

        transcribe(root, mono16k, segments, onStage)
        val spoken = segments.filter { it.text.isNotBlank() }
        if (spoken.isEmpty()) throw QuickException("Speech was detected but nothing could be transcribed.")
        onProgress(40)

        onStage("Translating to ${pack.displayName} (on-device)…")
        val mtDir = File(root, pack.mtDir)
        val tokenizer = SpTokenizer(File(mtDir, "tokenizer.json"))
        val translator = MarianTranslator(mtDir, tokenizer)
        val voiceDir = File(root, pack.voiceDir)
        val tts = createTts(voiceDir, pack)
        try {
            val sr = orig.sampleRate
            val gain = FloatArray(orig.frames) { 1f }
            val mixed = orig.samples.copyOf()
            val total = spoken.size
            var doneCount = 0
            for (seg in spoken) {
                val translated = try {
                    translator.translate(seg.text)
                } catch (e: Exception) {
                    ""
                }
                if (translated.isBlank()) { doneCount++; continue }
                onStage("Speaking ${pack.displayName} — line ${doneCount + 1} of $total…")
                val voice = synthesize(tts, translated, sr)
                placeVoice(mixed, gain, orig.channels, sr, seg, voice, spoken)
                doneCount++
                onProgress(40 + (55.0 * doneCount / total).toInt())
            }
            applyMix(orig, mixed, gain)
            onStage("Building the finished video…")
            val outFile = File(context.cacheDir, "quickdub_${pack.code}_${System.currentTimeMillis()}.mp4")
            MediaTools.muxWithNewAudio(context, videoUri,
                MediaTools.DecodedAudio(sr, orig.channels, mixed), outFile)
            onProgress(100)
            onStage("Done")
            return outFile
        } finally {
            try { translator.close() } catch (e: Exception) {}
            try { tts.release() } catch (e: Exception) {}
        }
    }

    // ------------------------------------------------------------------

    private fun detectSpeech(root: File, mono16k: FloatArray, onStage: (String) -> Unit): List<Segment> {
        onStage("Listening for speech…")
        val vad = Vad(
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
        val raw = ArrayList<Segment>()
        try {
            val window = 512
            var i = 0
            while (i < mono16k.size) {
                val n = min(window, mono16k.size - i)
                val chunk = FloatArray(window)
                mono16k.copyInto(chunk, 0, i, i + n)
                vad.acceptWaveform(chunk)
                while (!vad.empty()) {
                    val seg = vad.front()
                    raw.add(Segment(seg.start / 16000.0, (seg.start + seg.samples.size) / 16000.0))
                    vad.pop()
                }
                i += n
            }
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                raw.add(Segment(seg.start / 16000.0, (seg.start + seg.samples.size) / 16000.0))
                vad.pop()
            }
        } finally {
            try { vad.release() } catch (e: Exception) {}
        }
        // Merge neighbours closer than 0.35 s, split anything over 14 s,
        // drop slivers under 0.3 s.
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

    private fun transcribe(root: File, mono16k: FloatArray, segments: List<Segment>, onStage: (String) -> Unit) {
        val shared = File(root, "shared")
        val recognizer = OfflineRecognizer(
            context.assets,
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80, dither = 0f),
                modelConfig = OfflineModelConfig(
                    whisper = OfflineWhisperModelConfig(
                        encoder = File(shared, "tiny-encoder.int8.onnx").absolutePath,
                        decoder = File(shared, "tiny-decoder.int8.onnx").absolutePath,
                        language = "en",
                        task = "transcribe",
                        tailPaddings = 1000,
                        enableTokenTimestamps = false,
                        enableSegmentTimestamps = false
                    ),
                    tokens = File(shared, "tiny-tokens.txt").absolutePath,
                    numThreads = 4,
                    provider = "cpu",
                    debug = false
                )
            )
        )
        try {
            segments.forEachIndexed { idx, seg ->
                onStage("Transcribing — line ${idx + 1} of ${segments.size}…")
                val a = (seg.startSec * 16000).toInt().coerceIn(0, mono16k.size)
                val b = (seg.endSec * 16000).toInt().coerceIn(a, mono16k.size)
                if (b - a < 1600) return@forEachIndexed
                val slice = mono16k.copyOfRange(a, b)
                val stream = recognizer.createStream()
                try {
                    stream.acceptWaveform(slice, 16_000)
                    recognizer.decode(stream)
                    seg.text = recognizer.getResult(stream).text.trim()
                } finally {
                    stream.release()
                }
            }
        } finally {
            try { recognizer.release() } catch (e: Exception) {}
        }
    }

    private fun createTts(voiceDir: File, pack: QuickModels.LangPack): OfflineTts {
        return OfflineTts(
            context.assets,
            OfflineTtsConfig(
                model = OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = File(voiceDir, pack.voiceModel).absolutePath,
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
        val gap = FloatArray(ttsSr / 8) // 125 ms between split chunks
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
     * Fit the voice into the segment's slot (it may lean into the pause
     * that follows, up to +40% of the slot), WSOLA-stretch if needed,
     * then write it into [mixed] and mark the duck region in [gain].
     */
    private fun placeVoice(
        mixed: FloatArray, gain: FloatArray, channels: Int, sr: Int,
        seg: Segment, voiceIn: FloatArray, all: List<Segment>
    ) {
        if (voiceIn.isEmpty()) return
        val startFrame = (seg.startSec * sr).toInt()
        val slotFrames = ((seg.endSec - seg.startSec) * sr).toInt()
        val nextStart = all.firstOrNull { it.startSec > seg.startSec }?.startSec ?: (seg.endSec + 1.0)
        val allowanceEnd = min(nextStart - 0.05, seg.endSec + 0.4 * (seg.endSec - seg.startSec))
        val allowedFrames = maxOf(slotFrames, ((allowanceEnd - seg.startSec) * sr).toInt())
        var voice = voiceIn
        val rate = voice.size.toDouble() / maxOf(1, allowedFrames)
        if (rate > 1.02 || rate < 0.85) {
            voice = MediaTools.wsola(voice, rate.coerceIn(0.80, 1.35), sr)
        }
        if (voice.size > allowedFrames) {
            voice = voice.copyOf(allowedFrames)
            val fade = min(voice.size, (0.03 * sr).toInt())
            for (i in 0 until fade) {
                voice[voice.size - 1 - i] *= i.toFloat() / fade
            }
        }
        val endFrame = min(gain.size, startFrame + voice.size)
        // duck envelope: 20 ms ramps around the placed voice
        val ramp = (0.02 * sr).toInt()
        for (f in maxOf(0, startFrame - ramp) until min(gain.size, endFrame + ramp)) {
            val target = when {
                f < startFrame -> 1f - 0.88f * (f - (startFrame - ramp)).toFloat() / ramp
                f >= endFrame -> 0.12f + 0.88f * (f - endFrame).toFloat() / ramp
                else -> 0.12f
            }
            if (target < gain[f]) gain[f] = target
        }
        for (i in voice.indices) {
            val frame = startFrame + i
            if (frame < 0 || frame >= gain.size) continue
            val base = frame * channels
            for (c in 0 until channels) mixed[base + c] += voice[i]
        }
    }

    private fun applyMix(orig: MediaTools.DecodedAudio, mixed: FloatArray, gain: FloatArray) {
        var peak = 0f
        for (f in 0 until orig.frames) {
            val g = gain[f]
            val base = f * orig.channels
            for (c in 0 until orig.channels) {
                val v = orig.samples[base + c] * g + (mixed[base + c] - orig.samples[base + c])
                mixed[base + c] = v
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
            }
        }
        if (peak > 0.98f) {
            val scale = 0.98f / peak
            for (i in mixed.indices) mixed[i] *= scale
        }
    }

    companion object {
        const val MAX_SECONDS = 150.0
    }
}
