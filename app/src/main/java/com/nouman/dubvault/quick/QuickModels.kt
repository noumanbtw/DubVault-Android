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
 * (TEST-REPORT.md Phase 8B), and the downloader verifies the byte count
 * of every file before calling it done, so the numbers in the UI are
 * the numbers on the wire.
 *
 * Sources are the projects' own official releases only:
 *  - sherpa-onnx GitHub releases (ASR/VAD/TTS packs)
 *  - csukuangfj's sherpa-onnx model repos on HuggingFace (Whisper files)
 *  - Xenova's Opus-MT ONNX exports on HuggingFace (translation)
 * Models land in the app's private storage; nothing is bundled in the APK.
 */
object QuickModels {

    data class PackFile(val url: String, val relPath: String, val bytes: Long, val extractTarBz2: Boolean = false)

    data class LangPack(
        val code: String,
        val displayName: String,
        val mtDir: String,
        val voiceDir: String,
        val voiceModel: String,
        val files: List<PackFile>
    ) {
        val totalBytes: Long get() = files.sumOf { it.bytes }
    }

    private const val GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
    private const val HF_WHISPER = "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main"
    private const val HF_MT = "https://huggingface.co/Xenova"

    /** Shared by every language: VAD + Whisper-tiny (English ASR). */
    val sharedFiles: List<PackFile> = listOf(
        PackFile("$GH/asr-models/silero_vad_v5.onnx", "shared/silero_vad_v5.onnx", 2_313_101),
        PackFile("$HF_WHISPER/tiny-encoder.int8.onnx", "shared/tiny-encoder.int8.onnx", 12_937_772),
        PackFile("$HF_WHISPER/tiny-decoder.int8.onnx", "shared/tiny-decoder.int8.onnx", 89_855_401),
        PackFile("$HF_WHISPER/tiny-tokens.txt", "shared/tiny-tokens.txt", 816_730),
    )
    val sharedBytes: Long get() = sharedFiles.sumOf { it.bytes }

    val languages: List<LangPack> = listOf(
        LangPack(
            code = "es", displayName = "Spanish",
            mtDir = "mt-es", voiceDir = "voice-es", voiceModel = "es_ES-davefx-medium.onnx",
            files = listOf(
                PackFile("$HF_MT/opus-mt-en-es/resolve/main/onnx/encoder_model_int8.onnx", "mt-es/encoder_model_int8.onnx", 52_726_553),
                PackFile("$HF_MT/opus-mt-en-es/resolve/main/onnx/decoder_model_quantized.onnx", "mt-es/decoder_model_quantized.onnx", 59_842_102),
                PackFile("$HF_MT/opus-mt-en-es/resolve/main/onnx/decoder_with_past_model_quantized.onnx", "mt-es/decoder_with_past_model_quantized.onnx", 56_570_638),
                PackFile("$HF_MT/opus-mt-en-es/resolve/main/tokenizer.json", "mt-es/tokenizer.json", 6_262_682),
                PackFile("$GH/tts-models/vits-piper-es_ES-davefx-medium.tar.bz2", "voice-es.tar.bz2", 67_184_952, extractTarBz2 = true),
            )
        ),
        LangPack(
            code = "hi", displayName = "Hindi",
            mtDir = "mt-hi", voiceDir = "voice-hi", voiceModel = "hi_IN-pratham-medium.onnx",
            files = listOf(
                PackFile("$HF_MT/opus-mt-en-hi/resolve/main/onnx/encoder_model_int8.onnx", "mt-hi/encoder_model_int8.onnx", 51_164_441),
                PackFile("$HF_MT/opus-mt-en-hi/resolve/main/onnx/decoder_model_quantized.onnx", "mt-hi/decoder_model_quantized.onnx", 58_267_786),
                PackFile("$HF_MT/opus-mt-en-hi/resolve/main/onnx/decoder_with_past_model_quantized.onnx", "mt-hi/decoder_with_past_model_quantized.onnx", 54_996_322),
                PackFile("$HF_MT/opus-mt-en-hi/resolve/main/tokenizer.json", "mt-hi/tokenizer.json", 6_679_560),
                PackFile("$GH/tts-models/vits-piper-hi_IN-pratham-medium.tar.bz2", "voice-hi.tar.bz2", 67_238_438, extractTarBz2 = true),
            )
        ),
    )

    fun lang(code: String): LangPack = languages.first { it.code == code }

    fun root(context: Context): File {
        val base = context.getExternalFilesDir("quickmodels") ?: File(context.filesDir, "quickmodels")
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun sharedReady(context: Context): Boolean =
        sharedFiles.all { f -> File(root(context), f.relPath).let { it.exists() && it.length() == f.bytes } }

    fun voiceReady(context: Context, pack: LangPack): Boolean {
        val r = root(context)
        return File(r, "${pack.voiceDir}/${pack.voiceModel}").exists() &&
            File(r, "${pack.voiceDir}/tokens.txt").exists() &&
            File(r, "${pack.voiceDir}/espeak-ng-data").isDirectory
    }

    fun langReady(context: Context, pack: LangPack): Boolean {
        val r = root(context)
        val mtOk = pack.files.filter { !it.extractTarBz2 }.all { f ->
            File(r, f.relPath).let { it.exists() && it.length() == f.bytes }
        }
        return mtOk && voiceReady(context, pack)
    }

    fun ready(context: Context, pack: LangPack): Boolean = sharedReady(context) && langReady(context, pack)

    /** Human size for UI copy, e.g. "242.6 MB". */
    fun mb(bytes: Long): String = String.format("%.1f MB", bytes / 1_000_000.0)

    /**
     * Download everything [pack] needs (shared files first). Blocking —
     * call from a worker thread. [onProgress] gets (doneBytes, totalBytes)
     * across the whole set. Throws on any network/size failure; partial
     * files are kept only when complete (each lands via a .part rename).
     */
    fun download(context: Context, pack: LangPack, onProgress: (Long, Long) -> Unit) {
        val r = root(context)
        val todo = ArrayList<PackFile>()
        for (f in sharedFiles) if (!File(r, f.relPath).let { it.exists() && it.length() == f.bytes }) todo.add(f)
        for (f in pack.files) {
            if (f.extractTarBz2) {
                if (!voiceReady(context, pack)) todo.add(f)
            } else if (!File(r, f.relPath).let { it.exists() && it.length() == f.bytes }) todo.add(f)
        }
        val total = todo.sumOf { it.bytes }
        var done = 0L
        onProgress(0, total)
        for (f in todo) {
            val dest = File(r, f.relPath)
            fetch(f, dest) { n -> onProgress(done + n, total) }
            done += f.bytes
            onProgress(done, total)
            if (f.extractTarBz2) extractVoicePack(dest, File(r, pack.voiceDir))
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
