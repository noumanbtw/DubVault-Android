package com.nouman.dubvault.quick

import android.content.Context
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Quick Mode model packs: what to download, from where, and how big —
 * every size below was measured on the actual files during the build
 * (TEST-REPORT.md Phases 8B + 10), and the downloader verifies the byte
 * count of every file before calling it done.
 *
 * Phase 10: Quick Mode is organised as source→target PAIRS, because
 * English arrived as a target. Proven pairs (full chain validated at
 * model level on the build machine):
 *   en→es, en→hi (Phase 8B), hi→en, es→en (Phase 10).
 * Urdu→English is NOT offered: the maintained Xenova Opus-MT export
 * for opus-mt-ur-en returns HTTP 401 (no such export); the only
 * alternatives are unvalidated third-party uploads, which we do not
 * ship. Urdu→English works via Forge Link (PC, Argos ur→en).
 *
 * Sources are the projects' own official releases only:
 *  - sherpa-onnx GitHub releases (ASR/VAD/TTS packs)
 *  - csukuangfj's sherpa-onnx model repos on HuggingFace (Whisper files)
 *  - Xenova's Opus-MT ONNX exports on HuggingFace (translation)
 * Models land in the app's private storage; nothing is bundled in the APK.
 */
object QuickModels {

    data class PackFile(val url: String, val relPath: String, val bytes: Long, val extractTarBz2: Boolean = false)

    data class VoicePack(
        val code: String,
        val displayName: String,
        val voiceDir: String,
        val voiceModel: String,
        val tarball: PackFile
    )

    data class PairPack(
        val src: String,
        val tgt: String,
        val mtDir: String,
        val mtFiles: List<PackFile>,
        val voice: VoicePack
    ) {
        val code: String get() = "$src-$tgt"
        val label: String get() = "${langName(src)} → ${langName(tgt)}"
        val mtBytes: Long get() = mtFiles.sumOf { it.bytes }
        val totalBytes: Long get() = mtBytes + voice.tarball.bytes
    }

    fun langName(code: String): String = when (code) {
        "en" -> "English"; "es" -> "Spanish"; "hi" -> "Hindi"; "ur" -> "Urdu"
        else -> code
    }

    private const val GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    private const val HF_WHISPER = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main"
    private const val HF_MT = "https://huggingface.co/Xenova"

    /** Shared by every pair: Whisper-tiny (multilingual ASR).
     *  Phase 13: the Silero VAD model is GONE from the pack — its
     *  sherpa-onnx constructor was the proven on-device killer
     *  (v0.4.1 died inside it), and speech-finding now runs on
     *  FFmpeg silencedetect instead. Phones that already downloaded
     *  the VAD file simply stop requiring it; the file itself is
     *  ignored. */
    val sharedFiles: List<PackFile> = listOf(
        PackFile("$HF_WHISPER/tiny-encoder.int8.onnx", "shared/tiny-encoder.int8.onnx", 12_937_772),
        PackFile("$HF_WHISPER/tiny-decoder.int8.onnx", "shared/tiny-decoder.int8.onnx", 89_855_401),
        PackFile("$HF_WHISPER/tiny-tokens.txt", "shared/tiny-tokens.txt", 816_730),
    )
    val sharedBytes: Long get() = sharedFiles.sumOf { it.bytes }

    private fun mtFiles(repo: String, dir: String, enc: Long, dec: Long, decPast: Long, tok: Long): List<PackFile> = listOf(
        PackFile("$HF_MT/$repo/resolve/main/onnx/encoder_model_int8.onnx", "$dir/encoder_model_int8.onnx", enc),
        PackFile("$HF_MT/$repo/resolve/main/onnx/decoder_model_quantized.onnx", "$dir/decoder_model_quantized.onnx", dec),
        PackFile("$HF_MT/$repo/resolve/main/onnx/decoder_with_past_model_quantized.onnx", "$dir/decoder_with_past_model_quantized.onnx", decPast),
        PackFile("$HF_MT/$repo/resolve/main/tokenizer.json", "$dir/tokenizer.json", tok),
    )

    val voiceEs = VoicePack("es", "Spanish", "voice-es", "es_ES-davefx-medium.onnx",
        PackFile("$GH/tts-models/vits-piper-es_ES-davefx-medium.tar.bz2", "voice-es.tar.bz2", 67_184_952, extractTarBz2 = true))
    val voiceHi = VoicePack("hi", "Hindi", "voice-hi", "hi_IN-pratham-medium.onnx",
        PackFile("$GH/tts-models/vits-piper-hi_IN-pratham-medium.tar.bz2", "voice-hi.tar.bz2", 67_238_438, extractTarBz2 = true))
    val voiceEn = VoicePack("en", "English", "voice-en", "en_US-lessac-medium.onnx",
        PackFile("$GH/tts-models/vits-piper-en_US-lessac-medium.tar.bz2", "voice-en.tar.bz2", 67_230_653, extractTarBz2 = true))

    val pairs: List<PairPack> = listOf(
        PairPack("en", "es", "mt-es",
            mtFiles("opus-mt-en-es", "mt-es", 52_726_553, 59_842_102, 56_570_638, 6_262_682), voiceEs),
        PairPack("en", "hi", "mt-hi",
            mtFiles("opus-mt-en-hi", "mt-hi", 51_164_441, 58_267_786, 54_996_322, 6_679_560), voiceHi),
        PairPack("hi", "en", "mt-hien",
            mtFiles("opus-mt-hi-en", "mt-hien", 50_743_065, 57_843_118, 54_571_654, 6_578_153), voiceEn),
        PairPack("es", "en", "mt-esen",
            mtFiles("opus-mt-es-en", "mt-esen", 52_726_552, 59_842_102, 56_570_638, 6_262_682), voiceEn),
    )

    fun pair(code: String): PairPack = pairs.first { it.code == code }
    fun pair(src: String, tgt: String): PairPack? = pairs.firstOrNull { it.src == src && it.tgt == tgt }
    fun targetsFor(src: String): List<PairPack> = pairs.filter { it.src == src }
    val sources: List<String> get() = pairs.map { it.src }.distinct()

    fun root(context: Context): File {
        val base = context.getExternalFilesDir("quickmodels") ?: File(context.filesDir, "quickmodels")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun sharedReady(context: Context): Boolean =
        sharedFiles.all { f -> File(root(context), f.relPath).let { it.exists() && it.length() == f.bytes } }

    fun voiceReady(context: Context, voice: VoicePack): Boolean {
        val r = root(context)
        return File(r, "${voice.voiceDir}/${voice.voiceModel}").exists() &&
            File(r, "${voice.voiceDir}/tokens.txt").exists() &&
            File(r, "${voice.voiceDir}/espeak-ng-data").isDirectory
    }

    fun mtReady(context: Context, pair: PairPack): Boolean {
        val r = root(context)
        return pair.mtFiles.all { f -> File(r, f.relPath).let { it.exists() && it.length() == f.bytes } }
    }

    fun ready(context: Context, pair: PairPack): Boolean =
        sharedReady(context) && mtReady(context, pair) && voiceReady(context, pair.voice)

    /** Bytes still missing for [pair] (shared counted once). */
    fun missingBytes(context: Context, pair: PairPack): Long {
        var n = 0L
        if (!sharedReady(context)) n += sharedBytes
        if (!mtReady(context, pair)) n += pair.mtBytes
        if (!voiceReady(context, pair.voice)) n += pair.voice.tarball.bytes
        return n
    }

    /** Human size for UI copy, e.g. "242.6 MB". */
    fun mb(bytes: Long): String = String.format("%.1f MB", bytes / 1_000_000.0)

    /**
     * Download everything [pair] needs (shared files first). Blocking —
     * call from a worker thread. Throws on any network/size failure;
     * completed files are kept (each lands via a .part rename).
     */
    fun download(context: Context, pair: PairPack, onProgress: (Long, Long) -> Unit) {
        val r = root(context)
        val todo = ArrayList<PackFile>()
        for (f in sharedFiles) if (!File(r, f.relPath).let { it.exists() && it.length() == f.bytes }) todo.add(f)
        for (f in pair.mtFiles) if (!File(r, f.relPath).let { it.exists() && it.length() == f.bytes }) todo.add(f)
        if (!voiceReady(context, pair.voice)) todo.add(pair.voice.tarball)
        val total = todo.sumOf { it.bytes }
        var done = 0L
        onProgress(0, total)
        for (f in todo) {
            val dest = File(r, f.relPath)
            fetch(f, dest) { n -> onProgress(done + n, total) }
            done += f.bytes
            onProgress(done, total)
            if (f.extractTarBz2) extractVoicePack(dest, File(r, pair.voice.voiceDir))
        }
    }

    private fun fetch(f: PackFile, dest: File, onBytes: (Long) -> Unit) {
        dest.parentFile?.mkdirs()
        val part = File(dest.parentFile, dest.name + ".part")
        val conn = URL(f.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        val code = conn.responseCode
        if (code !in 200..299) throw IllegalStateException("HTTP $code for ${f.relPath}")
        conn.inputStream.use { input ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(256 * 1024)
                var n: Int
                var got = 0L
                while (input.read(buf).also { n = it } >= 0) {
                    if (n > 0) { out.write(buf, 0, n); got += n; onBytes(got) }
                }
            }
        }
        if (part.length() != f.bytes) {
            part.delete()
            throw IllegalStateException("Size mismatch for ${f.relPath}: got ${part.length()}, expected ${f.bytes}")
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw IllegalStateException("Could not move ${f.relPath} into place")
    }

    /** The Piper tarball wraps everything in a top folder; flatten it into [voiceDir]. */
    private fun extractVoicePack(tarball: File, voiceDir: File) {
        voiceDir.mkdirs()
        val fis = java.io.FileInputStream(tarball)
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(fis))).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                val rel = entry.name.substringAfter('/', "")
                if (rel.isNotEmpty()) {
                    val out = File(voiceDir, rel)
                    if (entry.isDirectory) out.mkdirs()
                    else {
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { o -> tar.copyTo(o) }
                    }
                }
                entry = tar.nextEntry
            }
        }
        tarball.delete()
    }
}
