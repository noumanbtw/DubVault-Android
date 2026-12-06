package com.nouman.dubvault.quick

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import org.json.JSONObject
import java.io.File

/**
 * Pre-flight engine self-test (Phase 13).
 *
 * Why this exists: v0.4.1 died inside the Silero VAD constructor —
 * the FIRST sherpa-onnx native call the pipeline ever made on the
 * owner's phone. No sherpa native call has ever succeeded on that
 * phone, and Whisper, Opus-MT (via sherpa's bundled
 * libonnxruntime) and Piper are all still unproven there. Rather
 * than discovering the next dead engine mid-dub, every Quick Mode
 * job now starts by exercising each remaining native engine, one
 * at a time, in the :dub process:
 *
 *   Whisper   — build the recogniser from the downloaded pack,
 *               decode 1 s of generated silence, release it.
 *   Translate — open the pair's three Opus-MT sessions and run one
 *               real (tiny) translation through the full
 *               encoder → decoder → decoder-with-past loop.
 *   Voice     — build the pair's Piper voice and synthesise one
 *               short word to a scratch buffer, release it.
 *
 * The caller writes a DubState crumb BEFORE each engine and the
 * running summary AFTER each, so if the :dub process dies inside a
 * native call the UI's stale-heartbeat detection names the exact
 * engine — the same crumb-before pattern that caught the VAD.
 * A caught failure stops the job BEFORE any time is wasted, with
 * an error card naming the engine.
 *
 * Results persist in filesDir/engine_test.json and are cached per
 * (app version + pair + model-file fingerprint): once all three
 * engines pass, later jobs skip straight past the test until an
 * app update or a model re-download changes the key. Failures are
 * persisted for display but never cached as valid — a failed
 * engine is re-tested on the next job.
 *
 * Replacement candidates, mapped in advance so a swap is a
 * decision, not a research project (see TEST-REPORT Phase 13):
 *   Whisper   → whisper.cpp via JNI (ggerganov/whisper.cpp ships
 *               an Android JNI wrapper + the same tiny model family
 *               in ggml form).
 *   Translate → official onnxruntime-android (already a dependency;
 *               the fix would be binding MarianTranslator to the
 *               Maven libonnxruntime instead of sherpa's bundled
 *               copy — a packaging change, not an engine change).
 *   Voice     → Piper's own JNI / a VITS build on the official
 *               onnxruntime-android, or pre-rendered via Forge Link.
 */
object EngineTest {

    data class Result(val engine: String, val ok: Boolean, val detail: String = "")

    private fun cacheFile(context: Context) = File(context.filesDir, "engine_test.json")

    // ---------------- cache ----------------

    /** Fingerprint of everything the engines load for [pair]: the
     *  on-disk lengths of the Whisper pair + tokens, the pair's MT
     *  files and the voice model. A re-download that changes any
     *  byte count (or an app update, via the version code) changes
     *  the key and forces a re-test. */
    fun cacheKey(context: Context, pair: QuickModels.PairPack): String {
        val root = QuickModels.root(context)
        fun len(rel: String): Long = File(root, rel).let { if (it.exists()) it.length() else -1L }
        val sb = StringBuilder()
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            sb.append("v").append(pi.longVersionCode)
        } catch (e: Exception) {
            sb.append("v?")
        }
        sb.append('|').append(pair.code)
        sb.append('|').append(len("shared/tiny-encoder.int8.onnx"))
        sb.append('|').append(len("shared/tiny-decoder.int8.onnx"))
        sb.append('|').append(len("shared/tiny-tokens.txt"))
        for (f in pair.mtFiles) sb.append('|').append(len(f.relPath))
        sb.append('|').append(len("${pair.voice.voiceDir}/${pair.voice.voiceModel}"))
        return sb.toString()
    }

    fun summary(results: List<Result>): String =
        results.joinToString(" · ") { "${it.engine} ${if (it.ok) "✓" else "✗"}" }

    fun detailLines(results: List<Result>): String =
        results.joinToString("\n") {
            if (it.ok) "${it.engine}: OK" else "${it.engine}: FAILED — ${it.detail}"
        }

    /** The persisted results IF they belong to the current cache
     *  key (any app/pack state). Used by the UI to render the
     *  Engines line without running anything. */
    fun persisted(context: Context, pair: QuickModels.PairPack): List<Result>? {
        return try {
            val f = cacheFile(context)
            if (!f.exists()) return null
            val j = JSONObject(f.readText())
            if (j.optString("key") != cacheKey(context, pair)) return null
            val arr = j.optJSONArray("results") ?: return null
            val out = ArrayList<Result>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(Result(o.optString("engine"), o.optBoolean("ok"), o.optString("detail")))
            }
            out.ifEmpty { null }
        } catch (e: Exception) { null }
    }

    private fun persist(context: Context, pair: QuickModels.PairPack, results: List<Result>) {
        try {
            val j = JSONObject()
            j.put("key", cacheKey(context, pair))
            j.put("ts", System.currentTimeMillis())
            val arr = org.json.JSONArray()
            for (r in results) {
                val o = JSONObject()
                o.put("engine", r.engine); o.put("ok", r.ok); o.put("detail", r.detail)
                arr.put(o)
            }
            j.put("results", arr)
            val f = cacheFile(context)
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(j.toString())
            if (!tmp.renameTo(f)) { f.writeText(j.toString()); tmp.delete() }
        } catch (e: Exception) {
            // Caching must never fail a job.
        }
    }

    // ---------------- the tests ----------------

    /**
     * Run all three engine tests in sequence. [crumb] fires BEFORE
     * each engine (so a native death leaves the engine's name as
     * the last stage); [onResults] fires after each with the
     * results so far (so the summary the UI shows is never behind
     * reality). Each test is individually wrapped — a caught
     * failure is data, not an exception. Blocking; :dub only.
     */
    fun runAll(
        context: Context,
        pair: QuickModels.PairPack,
        crumb: (String) -> Unit,
        onResults: (List<Result>) -> Unit
    ): List<Result> {
        val results = ArrayList<Result>()
        crumb("Engine check · Whisper")
        results.add(testWhisper(context, pair))
        onResults(ArrayList(results))
        crumb("Engine check · Translate")
        results.add(testTranslate(context, pair))
        onResults(ArrayList(results))
        crumb("Engine check · Voice")
        results.add(testVoice(context, pair))
        onResults(ArrayList(results))
        persist(context, pair, results)
        return results
    }

    /**
     * The job-entry gate: if a cached all-pass exists for the
     * current key, return it untouched (fast path — no native calls
     * at all). Otherwise run the full test. The caller decides what
     * a failure means (QuickDubService stops the job).
     */
    fun ensure(
        context: Context,
        pair: QuickModels.PairPack,
        crumb: (String) -> Unit,
        onResults: (List<Result>) -> Unit
    ): List<Result> {
        val cached = persisted(context, pair)
        if (cached != null && cached.size == 3 && cached.all { it.ok }) {
            onResults(cached)
            return cached
        }
        return runAll(context, pair, crumb, onResults)
    }

    /** Sherpa Whisper: construct the recogniser exactly as the
     *  pipeline does, decode 1 s of silence, release. The decode of
     *  pure silence is deliberately content-free — this tests that
     *  the native stack LIVES, not what it hears. */
    private fun testWhisper(context: Context, pair: QuickModels.PairPack): Result {
        val shared = File(QuickModels.root(context), "shared")
        var recognizer: OfflineRecognizer? = null
        return try {
            recognizer = OfflineRecognizer(
                context.assets,
                OfflineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80, dither = 0f),
                    modelConfig = OfflineModelConfig(
                        whisper = OfflineWhisperModelConfig(
                            encoder = File(shared, "tiny-encoder.int8.onnx").absolutePath,
                            decoder = File(shared, "tiny-decoder.int8.onnx").absolutePath,
                            language = pair.src,
                            task = "transcribe",
                            tailPaddings = 1000,
                            enableTokenTimestamps = false,
                            enableSegmentTimestamps = false
                        ),
                        tokens = File(shared, "tiny-tokens.txt").absolutePath,
                        numThreads = 2,
                        provider = "cpu",
                        debug = false
                    )
                )
            )
            val stream = recognizer.createStream()
            try {
                stream.acceptWaveform(FloatArray(16_000), 16_000)
                recognizer.decode(stream)
                recognizer.getResult(stream)
            } finally {
                stream.release()
            }
            Result("Whisper", true)
        } catch (e: Throwable) {
            Result("Whisper", false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { recognizer?.release() } catch (e: Exception) {}
        }
    }

    /** Opus-MT on ONNX Runtime: open the pair's three sessions and
     *  run one short real translation end-to-end (encoder, first
     *  decoder, decoder-with-past) — session creation alone would
     *  not exercise the JNI run path that binds to sherpa's
     *  libonnxruntime. The probe sentence is in the SOURCE
     *  language, as a real line would be. */
    private fun testTranslate(context: Context, pair: QuickModels.PairPack): Result {
        val mtDir = File(QuickModels.root(context), pair.mtDir)
        var translator: MarianTranslator? = null
        return try {
            translator = MarianTranslator(mtDir, SpTokenizer(File(mtDir, "tokenizer.json")))
            val probe = when (pair.src) {
                "hi" -> "नमस्ते"
                "es" -> "Hola."
                else -> "Hello."
            }
            translator.translate(probe)
            Result("Translate", true)
        } catch (e: Throwable) {
            Result("Translate", false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { translator?.close() } catch (e: Exception) {}
        }
    }

    /** Sherpa Piper TTS: build the pair's voice exactly as the
     *  pipeline does and synthesise one short word; an empty sample
     *  buffer counts as failure (a voice that "loads" but cannot
     *  speak is not a pass). */
    private fun testVoice(context: Context, pair: QuickModels.PairPack): Result {
        val voiceDir = File(QuickModels.root(context), pair.voice.voiceDir)
        var tts: com.k2fsa.sherpa.onnx.OfflineTts? = null
        return try {
            tts = QuickDub.newTts(context, voiceDir, pair.voice)
            val word = when (pair.voice.code) {
                "hi" -> "नमस्ते"
                "es" -> "Hola"
                else -> "Hello"
            }
            val audio = tts.generate(word, 0, 1.0f)
            if (audio.samples.isNotEmpty()) Result("Voice", true)
            else Result("Voice", false, "voice loaded but produced no audio")
        } catch (e: Throwable) {
            Result("Voice", false, "${e.javaClass.simpleName}: ${e.message}")
        } finally {
            try { tts?.release() } catch (e: Exception) {}
        }
    }
}
